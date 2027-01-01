//! Encrypted, non-solid 7z writer for the instance JNI methods on EncryptedSevenZipWriter.

use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufReader, Read, Write};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, TryLockError};

use jni::objects::{JByteArray, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong};
use jni::JNIEnv;
use sevenz_rust2::encoder_options::{AesEncoderOptions, Lzma2Options};
use sevenz_rust2::{ArchiveEntry, ArchiveWriter, EncoderMethod, NtTime};

const CHUNK_SIZE: usize = 256 * 1024;
static NEXT_ID: AtomicI64 = AtomicI64::new(1);
static SESSIONS: OnceLock<Mutex<HashMap<i64, Arc<Mutex<Session>>>>> = OnceLock::new();

struct Session {
    writer: Option<EncryptedWriter>,
    failed: bool,
}

struct EncryptedWriter {
    writer: ArchiveWriter<File>,
    password: String,
    level: i32,
}

impl EncryptedWriter {
    fn configure_encryption(&mut self) {
        let codec = if self.level == 0 {
            EncoderMethod::COPY.into()
        } else {
            Lzma2Options::from_level(if self.level == -1 {
                6
            } else {
                self.level as u32
            })
            .into()
        };
        // Each independent file and the header need a fresh salt/IV, not cloned AES options.
        let mut aes = AesEncoderOptions::new(self.password.as_str().into());
        aes.num_cycles_power = 19;
        self.writer.set_content_methods(vec![aes.into(), codec]);
    }

    fn push_archive_entry<R: Read>(
        &mut self,
        entry: ArchiveEntry,
        input: Option<R>,
    ) -> io::Result<()> {
        self.configure_encryption();
        self.writer
            .push_archive_entry(entry, input)
            .map(|_| ())
            .map_err(other)
    }

    fn finish(mut self) -> io::Result<File> {
        self.configure_encryption();
        self.writer.finish().map_err(other)
    }
}

fn sessions() -> &'static Mutex<HashMap<i64, Arc<Mutex<Session>>>> {
    SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn other(error: impl std::fmt::Display) -> io::Error {
    io::Error::other(error.to_string())
}

// Used both by JNI and by read-back tests. Never create a path supplied by Java.
fn open_writer(
    path: &Path,
    password: &str,
    encrypt_headers: bool,
    level: i32,
) -> io::Result<EncryptedWriter> {
    if password.is_empty() {
        return Err(other("7z encryption requires a non-empty password"));
    }
    if !(-1..=9).contains(&level) {
        return Err(other("7z compression level must be -1 or 0..9"));
    }
    let file = File::options()
        .read(true)
        .write(true)
        .truncate(true)
        .open(path)?;
    let mut writer = ArchiveWriter::new(file).map_err(other)?;
    writer.set_encrypt_header(encrypt_headers);
    Ok(EncryptedWriter {
        writer,
        password: password.to_owned(),
        level,
    })
}

fn open_session(path: &Path, password: &str, encrypt_headers: bool, level: i32) -> io::Result<i64> {
    let writer = open_writer(path, password, encrypt_headers, level)?;
    #[allow(deprecated)] // Keep compatibility with the Android Rust toolchain before try_update.
    let id = NEXT_ID
        .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |id| id.checked_add(1))
        .map_err(|_| other("7z session IDs exhausted"))?;
    sessions().lock().map_err(other)?.insert(
        id,
        Arc::new(Mutex::new(Session {
            writer: Some(writer),
            failed: false,
        })),
    );
    Ok(id)
}

fn get_session(id: i64) -> io::Result<Arc<Mutex<Session>>> {
    sessions()
        .lock()
        .map_err(other)?
        .get(&id)
        .cloned()
        .ok_or_else(|| other("Invalid or closed 7z writer handle"))
}

fn lock_session(session: &Mutex<Session>) -> io::Result<MutexGuard<'_, Session>> {
    match session.try_lock() {
        Ok(guard) => Ok(guard),
        Err(TryLockError::WouldBlock) => Err(other("7z writer is busy or reentered")),
        Err(TryLockError::Poisoned(error)) => {
            let mut guard = error.into_inner();
            guard.failed = true;
            Ok(guard)
        }
    }
}

fn make_entry(
    name: String,
    size: i64,
    mtime_millis: i64,
    mode: i32,
    kind: i32,
) -> io::Result<ArchiveEntry> {
    if name.is_empty() || name.contains('\0') {
        return Err(other("7z entry name must be non-empty and contain no NUL"));
    }
    if size < 0 || (kind == 1 && size != 0) {
        return Err(other(
            "7z entry size must be non-negative; directory size must be zero",
        ));
    }
    let file_type = match kind {
        0 => 0o100000,
        1 => 0o040000,
        2 => 0o120000,
        _ => return Err(other("Invalid 7z entry type")),
    };
    let mut entry = if kind == 1 {
        ArchiveEntry::new_directory(&name)
    } else {
        ArchiveEntry::new_file(&name)
    };
    entry.size = size as u64;
    // 7-Zip's Unix extension: st_mode in the high 16 bits, DOS bits below.
    let posix_mode = file_type | (mode as u32 & 0o7777);
    let dos = if kind == 1 { 0x10 } else { 0x20 } | if posix_mode & 0o222 == 0 { 1 } else { 0 };
    entry.has_windows_attributes = true;
    entry.windows_attributes = (posix_mode << 16) | 0x8000 | dos;
    if mtime_millis != -1 {
        let ticks = i128::from(u64::from(NtTime::UNIX_EPOCH)) + i128::from(mtime_millis) * 10_000;
        let ticks =
            u64::try_from(ticks).map_err(|_| other("7z modification time is out of range"))?;
        entry.has_last_modified_date = true;
        entry.last_modified_date = NtTime::new(ticks);
    }
    Ok(entry)
}

/// Check metadata against the stream without truncating excess data or accepting early EOF.
struct SizedInput<R> {
    inner: R,
    remaining: u64,
}

impl<R: Read> Read for SizedInput<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        let n = self.inner.read(buf)?;
        if n as u64 > self.remaining {
            return Err(other("InputStream exceeds the declared 7z entry size"));
        }
        if n == 0 && self.remaining != 0 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "InputStream is shorter than the declared 7z entry size",
            ));
        }
        self.remaining -= n as u64;
        Ok(n)
    }
}

fn add_entry<R: Read>(
    session: &mut Session,
    entry: ArchiveEntry,
    input: Option<R>,
) -> io::Result<()> {
    if session.failed {
        return Err(other("7z writer failed; discard this session"));
    }
    let writer = session
        .writer
        .as_mut()
        .ok_or_else(|| other("Invalid or closed 7z writer handle"))?;
    let size = entry.size;
    // Remain failed on an encoding error or panic; partial compressed data cannot be recovered.
    session.failed = true;
    let result = writer.push_archive_entry(
        entry,
        input.map(|inner| SizedInput {
            inner,
            remaining: size,
        }),
    );
    result.map_err(other)?;
    session.failed = false;
    Ok(())
}

fn close_session(id: i64, finish: bool) -> io::Result<()> {
    let session = get_session(id)?;
    let mut session = lock_session(&session)?;
    let writer = session
        .writer
        .take()
        .ok_or_else(|| other("Invalid or closed 7z writer handle"))?;
    sessions().lock().map_err(other)?.remove(&id);
    if finish {
        if session.failed {
            return Err(other(
                "Cannot finish a failed 7z writer; temporary file must be discarded",
            ));
        }
        writer.finish()?.flush()?;
    }
    // ArchiveWriter has no auto-finish-on-drop: abort leaves no valid signature/tail.
    Ok(())
}

struct JavaInput<'env, 'local, 'input> {
    env: &'env mut JNIEnv<'local>,
    input: &'input JObject<'local>,
    array: JByteArray<'local>,
    bytes: Vec<i8>,
}

impl<'env, 'local, 'input> JavaInput<'env, 'local, 'input> {
    fn new(env: &'env mut JNIEnv<'local>, input: &'input JObject<'local>) -> io::Result<Self> {
        let array = env.new_byte_array(CHUNK_SIZE as i32).map_err(other)?;
        Ok(Self {
            env,
            input,
            array,
            bytes: vec![0; CHUNK_SIZE],
        })
    }
}

impl Read for JavaInput<'_, '_, '_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        let len = buf.len().min(CHUNK_SIZE);
        let n = self
            .env
            .call_method(
                self.input,
                "read",
                "([BII)I",
                &[
                    JValue::Object(self.array.as_ref()),
                    JValue::Int(0),
                    JValue::Int(len as i32),
                ],
            )
            .and_then(|value| value.i())
            .map_err(other)?;
        if n == -1 {
            return Ok(0);
        }
        if n <= 0 || n as usize > len {
            return Err(other("InputStream.read returned an invalid byte count"));
        }
        let n = n as usize;
        self.env
            .get_byte_array_region(&self.array, 0, &mut self.bytes[..n])
            .map_err(other)?;
        for (out, &byte) in buf[..n].iter_mut().zip(&self.bytes[..n]) {
            *out = byte as u8;
        }
        Ok(n)
    }
}

// Never clear or replace a pending Java exception, including InterruptedIOException.
fn boundary<'local, T: Default>(
    env: &mut JNIEnv<'local>,
    work: impl FnOnce(&mut JNIEnv<'local>) -> io::Result<T>,
) -> T {
    let result = catch_unwind(AssertUnwindSafe(|| work(env)));
    let error = match result {
        Ok(Ok(value)) => return value,
        Ok(Err(error)) => error.to_string(),
        Err(_) => "Panic in encrypted 7z writer".to_owned(),
    };
    if matches!(env.exception_check(), Ok(false)) {
        let _ = env.throw_new("java/io/IOException", error);
    }
    T::default()
}

#[no_mangle]
pub extern "system" fn Java_me_zhanghai_android_files_provider_archive_archiver_EncryptedSevenZipWriter_nativeOpen(
    mut env: JNIEnv,
    _this: JObject,
    path: JString,
    password: JString,
    encrypt_headers: jboolean,
    level: jint,
) -> jlong {
    boundary(&mut env, |env| {
        let path: String = env.get_string(&path).map_err(other)?.into();
        let password: String = env.get_string(&password).map_err(other)?.into();
        open_session(Path::new(&path), &password, encrypt_headers != 0, level)
    })
}

#[no_mangle]
pub extern "system" fn Java_me_zhanghai_android_files_provider_archive_archiver_EncryptedSevenZipWriter_nativeAdd<
    'local,
>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    name: JString<'local>,
    size: jlong,
    mtime_millis: jlong,
    mode: jint,
    kind: jint,
    input: JObject<'local>,
) {
    boundary(&mut env, |env| {
        let session = get_session(handle)?;
        let mut session = lock_session(&session)?;
        let name: String = env.get_string(&name).map_err(other)?.into();
        let entry = make_entry(name, size, mtime_millis, mode, kind)?;
        if kind == 1 {
            if !input.is_null() {
                return Err(other("Directory entry must not have an InputStream"));
            }
            add_entry::<io::Empty>(&mut session, entry, None)
        } else if input.is_null() {
            if size != 0 || kind == 2 {
                return Err(other("File or symbolic link requires an InputStream"));
            }
            add_entry::<io::Empty>(&mut session, entry, None)
        } else {
            let input = JavaInput::new(env, &input)?;
            add_entry(
                &mut session,
                entry,
                Some(BufReader::with_capacity(CHUNK_SIZE, input)),
            )
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_me_zhanghai_android_files_provider_archive_archiver_EncryptedSevenZipWriter_nativeClose(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    finish: jboolean,
) {
    boundary(&mut env, |_| close_session(handle, finish != 0));
}

#[cfg(test)]
mod tests {
    use super::*;
    use sevenz_rust2::{Archive, ArchiveReader, Password};
    use std::io::Seek;
    use std::path::PathBuf;

    struct TempFile(PathBuf);
    impl TempFile {
        fn new() -> Self {
            static ID: AtomicI64 = AtomicI64::new(1);
            let path = std::env::temp_dir().join(format!(
                "om-7z-writer-{}-{}.7z",
                std::process::id(),
                ID.fetch_add(1, Ordering::Relaxed)
            ));
            File::options()
                .write(true)
                .create_new(true)
                .open(&path)
                .unwrap();
            Self(path)
        }
    }
    impl Drop for TempFile {
        fn drop(&mut self) {
            let _ = std::fs::remove_file(&self.0);
        }
    }

    const PASSWORD: &str = "  clave \u{00f1} \u{9f99}\u{1f512}  ";

    #[test]
    fn independent_streams_use_fresh_aes_properties_and_strong_kdf() {
        let path = TempFile::new();
        let mut writer = open_writer(&path.0, PASSWORD, true, 0).unwrap();
        let data = [42u8; 32];
        for name in ["first", "second"] {
            writer
                .push_archive_entry(
                    make_entry(name.into(), data.len() as i64, -1, 0o644, 0).unwrap(),
                    Some(data.as_slice()),
                )
                .unwrap();
        }
        let mut file = writer.finish().unwrap();
        file.rewind().unwrap();
        let archive = Archive::read(&mut file, &Password::from(PASSWORD)).unwrap();
        let properties: Vec<_> = archive
            .blocks
            .iter()
            .flat_map(|block| &block.coders)
            .filter(|coder| coder.encoder_method_id() == EncoderMethod::ID_AES256_SHA256)
            .map(|coder| coder.properties())
            .collect();
        assert_eq!(properties.len(), 2);
        assert!(properties.iter().all(|props| props[0] & 0x3f == 19));
        assert!(properties.iter().all(|props| props.len() == 34));
        assert_ne!(&properties[0][2..18], &properties[1][2..18]);
        assert_ne!(&properties[0][18..34], &properties[1][18..34]);
    }

    #[test]
    fn encrypted_round_trip_headers_store_and_compression() {
        let data = vec![b'x'; CHUNK_SIZE * 3 + 17];
        for level in [0, 1, -1] {
            for headers in [false, true] {
                let file = TempFile::new();
                let mut session = Session {
                    writer: Some(open_writer(&file.0, PASSWORD, headers, level).unwrap()),
                    failed: false,
                };
                add_entry::<io::Empty>(
                    &mut session,
                    make_entry("\u{9f99}/".into(), 0, -1, 0o755, 1).unwrap(),
                    None,
                )
                .unwrap();
                add_entry::<io::Empty>(
                    &mut session,
                    make_entry("\u{9f99}/empty".into(), 0, -1, 0o644, 0).unwrap(),
                    None,
                )
                .unwrap();
                add_entry(
                    &mut session,
                    make_entry("empty-stream".into(), 0, -1, 0o644, 0).unwrap(),
                    Some(io::empty()),
                )
                .unwrap();
                add_entry(
                    &mut session,
                    make_entry(
                        "\u{9f99}/data".into(),
                        data.len() as i64,
                        1_700_000_000_123,
                        0o100640,
                        0,
                    )
                    .unwrap(),
                    Some(data.as_slice()),
                )
                .unwrap();
                let target = "\u{9f99}/data".as_bytes();
                add_entry(
                    &mut session,
                    make_entry("link".into(), target.len() as i64, -1, 0o120777, 2).unwrap(),
                    Some(target),
                )
                .unwrap();
                session
                    .writer
                    .take()
                    .unwrap()
                    .finish()
                    .unwrap()
                    .flush()
                    .unwrap();

                let missing = Archive::open(&file.0);
                assert_eq!(missing.is_err(), headers);
                let mut reader = ArchiveReader::open(&file.0, PASSWORD.into()).unwrap();
                let archive = reader.archive();
                assert!(!archive.is_solid);
                assert_eq!(archive.blocks.len(), 3);
                assert_eq!(archive.files.len(), 5);
                let dir = &archive.files[0];
                assert!(dir.is_directory && !dir.has_stream && !dir.is_anti_item);
                assert_eq!(dir.windows_attributes >> 16, 0o040755);
                let empty = &archive.files[1];
                assert!(!empty.is_directory && !empty.has_stream && !empty.has_last_modified_date);
                assert_eq!(empty.size, 0);
                assert_eq!(archive.files[2].size, 0);
                let entry = &archive.files[3];
                assert_eq!(entry.size, data.len() as u64);
                assert_eq!(entry.windows_attributes >> 16, 0o100640);
                assert_eq!(
                    u64::from(entry.last_modified_date),
                    u64::from(NtTime::UNIX_EPOCH) + 1_700_000_000_123 * 10_000
                );
                assert!(
                    archive.is_file_encrypted(2)
                        && archive.is_file_encrypted(3)
                        && archive.is_file_encrypted(4)
                );
                assert_eq!(archive.files[4].windows_attributes >> 16, 0o120777);
                assert!(archive.files[4].has_stream && !archive.files[4].is_directory);
                if level == 0 {
                    assert!(entry.compressed_size >= entry.size);
                } else {
                    assert!(entry.compressed_size < entry.size / 10);
                }
                let mut contents = HashMap::new();
                reader
                    .for_each_entries(|entry, input| {
                        let mut bytes = Vec::new();
                        input.read_to_end(&mut bytes)?;
                        contents.insert(entry.name.clone(), bytes);
                        Ok(true)
                    })
                    .unwrap();
                assert_eq!(contents["\u{9f99}/data"], data);
                assert_eq!(contents["link"], target);
                assert!(contents["\u{9f99}/empty"].is_empty());
                assert!(contents["empty-stream"].is_empty());
                let wrong = ArchiveReader::open(&file.0, Password::from("wrong"));
                if headers {
                    assert!(wrong.is_err());
                } else {
                    assert!(wrong
                        .unwrap()
                        .for_each_entries(|_, input| {
                            io::copy(input, &mut io::sink())?;
                            Ok(true)
                        })
                        .is_err());
                }
            }
        }
    }

    #[test]
    fn close_is_once_and_abort_is_not_an_archive() {
        for finish in [false, true] {
            let file = TempFile::new();
            let id = open_session(&file.0, PASSWORD, true, 0).unwrap();
            close_session(id, finish).unwrap();
            assert!(close_session(id, finish).is_err());
            assert!(get_session(id).is_err());
            assert_eq!(
                Archive::open_with_password(&file.0, &PASSWORD.into()).is_ok(),
                finish
            );
        }
        assert!(close_session(0, true).is_err());
        assert!(get_session(-1).is_err());
    }

    #[test]
    fn invalid_options_do_not_truncate_or_create_files() {
        let file = TempFile::new();
        std::fs::write(&file.0, b"keep").unwrap();
        for (password, level) in [("", 0), (PASSWORD, -2), (PASSWORD, 10)] {
            assert!(open_writer(&file.0, password, false, level).is_err());
            assert_eq!(std::fs::read(&file.0).unwrap(), b"keep");
        }
        let missing = file.0.with_extension("missing");
        assert!(open_writer(&missing, PASSWORD, false, 0).is_err());
        assert!(!missing.exists());
        assert!(make_entry("dir".into(), 1, -1, 0, 1).is_err());
        assert!(make_entry("file".into(), -1, -1, 0, 0).is_err());
        assert!(make_entry("file".into(), 0, -1, 0, 3).is_err());
        assert!(make_entry("file".into(), 0, i64::MAX, 0, 0).is_err());
        let before_epoch = make_entry("file".into(), 0, -2, 0o444, 0).unwrap();
        assert_eq!(
            u64::from(before_epoch.last_modified_date),
            u64::from(NtTime::UNIX_EPOCH) - 20_000
        );
        assert_ne!(before_epoch.windows_attributes & 1, 0);
    }

    #[test]
    fn size_mismatch_and_read_errors_require_discard() {
        struct Broken;
        impl Read for Broken {
            fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
                Err(other("input failed"))
            }
        }
        for input in [b"".as_slice(), b"too long".as_slice()] {
            let file = TempFile::new();
            let id = open_session(&file.0, PASSWORD, true, 0).unwrap();
            let session = get_session(id).unwrap();
            {
                let mut session = session.lock().unwrap();
                assert!(add_entry(
                    &mut session,
                    make_entry("file".into(), 2, -1, 0o644, 0).unwrap(),
                    Some(input)
                )
                .is_err());
                assert!(add_entry(
                    &mut session,
                    make_entry("another".into(), 0, -1, 0o644, 0).unwrap(),
                    Some(io::empty())
                )
                .is_err());
            }
            assert!(close_session(id, true).is_err());
            assert!(get_session(id).is_err());
            assert!(Archive::open(&file.0).is_err());
        }
        let file = TempFile::new();
        let id = open_session(&file.0, PASSWORD, true, 0).unwrap();
        assert!(add_entry(
            &mut get_session(id).unwrap().lock().unwrap(),
            make_entry("file".into(), 2, -1, 0o644, 0).unwrap(),
            Some(Broken)
        )
        .is_err());
        close_session(id, false).unwrap();
    }

    #[test]
    fn busy_session_is_rejected_without_losing_handle() {
        let file = TempFile::new();
        let id = open_session(&file.0, PASSWORD, false, 0).unwrap();
        let session = get_session(id).unwrap();
        let guard = session.lock().unwrap();
        assert!(close_session(id, false).is_err());
        assert!(get_session(id).is_ok());
        drop(guard);
        close_session(id, false).unwrap();
    }

    #[test]
    fn panic_poisoned_session_can_be_discarded() {
        let file = TempFile::new();
        let id = open_session(&file.0, PASSWORD, false, 0).unwrap();
        let session = get_session(id).unwrap();
        assert!(catch_unwind(AssertUnwindSafe(|| {
            let _guard = session.lock().unwrap();
            panic!("simulate encoder panic");
        }))
        .is_err());
        assert!(lock_session(&session).unwrap().failed);
        close_session(id, false).unwrap();
        assert!(get_session(id).is_err());
    }
}
