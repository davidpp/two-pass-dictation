use std::cell::Cell;
use std::fs;
use std::io::{self, Read};
use std::path::PathBuf;
use std::process::Command;
use std::sync::atomic::{AtomicUsize, Ordering};
use two_pass_dictation_models::{Error, Manifest, Model, ModelFile, Status};

const FILES: &[ModelFile<'_>] = &[
    ModelFile {
        name: "seeds.dat",
        size: 6,
        sha256: "7957bdf8ea97bea330a7e03361617f09d58f59a9db836ecac295571e45a6314e",
    },
    ModelFile {
        name: "flowers.dat",
        size: 6,
        sha256: "42E4669BE8EBB4702CF5E6748A4B29201330959A7D8B1502CE12735C92552A7E",
    },
];
const MANIFEST: Manifest<'_> = Manifest {
    revision: "spring-1.0",
    files: FILES,
};

struct Scratch(PathBuf);

impl Scratch {
    fn new() -> Self {
        static NEXT: AtomicUsize = AtomicUsize::new(0);
        let path = std::env::temp_dir().join(format!(
            "model-store-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&path).unwrap();
        Self(path)
    }

    fn model(&self) -> Model<'static> {
        Model::new(self.0.join("store"), MANIFEST).unwrap()
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        fs::remove_dir_all(&self.0).unwrap();
    }
}

fn fixture(name: &str) -> io::Result<&'static [u8]> {
    match name {
        "seeds.dat" => Ok(b"sprout"),
        "flowers.dat" => Ok(b"bloom!"),
        _ => panic!("unexpected filename"),
    }
}

fn install(model: &Model<'_>) {
    model.install(fixture, |_| {}, || false).unwrap();
}

#[test]
fn invalid_manifests_never_touch_storage() {
    let tmp = Scratch::new();
    let root = tmp.0.join("store");
    assert!(matches!(
        Model::new("relative", MANIFEST),
        Err(Error::UnsafePath)
    ));
    for name in [
        "",
        ".",
        "..",
        "../escape",
        "/tmp",
        "a/b",
        "x\\y",
        "C:part",
        ".writer",
        ".disabled",
        ".lock",
        ".partial",
        "nul",
        "Lpt1.dat",
        "end.",
        "tail ",
        "a\0b",
    ] {
        assert!(
            matches!(
                Model::new(
                    &root,
                    Manifest {
                        revision: name,
                        ..MANIFEST
                    }
                ),
                Err(Error::UnsafePath)
            ),
            "{name:?}"
        );
        let files = &[ModelFile { name, ..FILES[0] }];
        assert!(
            matches!(
                Model::new(&root, Manifest { files, ..MANIFEST }),
                Err(Error::UnsafePath)
            ),
            "{name:?}"
        );
    }
    let bad_hex = "X".repeat(64);
    for files in [
        &[][..],
        &[
            FILES[0],
            ModelFile {
                name: "SEEDS.dat",
                ..FILES[0]
            },
        ],
        &[
            FILES[0],
            ModelFile {
                size: u64::MAX,
                ..FILES[1]
            },
        ],
        &[ModelFile {
            sha256: "123",
            ..FILES[0]
        }],
        &[ModelFile {
            sha256: &bad_hex,
            ..FILES[0]
        }],
    ] {
        assert!(matches!(
            Model::new(&root, Manifest { files, ..MANIFEST }),
            Err(Error::InvalidManifest)
        ));
    }
    assert!(!root.exists());
}

struct Slow(&'static [u8]);

impl Read for Slow {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let limit = 2.min(buf.len());
        self.0.read(&mut buf[..limit])
    }
}

#[test]
fn progress_is_cumulative_publication_is_last_and_writers_are_serialized() {
    let tmp = Scratch::new();
    let model = tmp.model();
    assert_eq!(model.total_bytes(), 12);
    assert_eq!(model.status().unwrap(), Status::Missing);
    assert!(!tmp.0.join("store").exists());
    let mut counts = Vec::new();
    model
        .install(
            |name| fixture(name).map(Slow),
            |n| {
                counts.push(n);
                assert!(!model.path().exists());
                assert!(matches!(tmp.model().remove(), Err(Error::Busy)));
                assert!(matches!(
                    tmp.model().install(fixture, |_| {}, || false),
                    Err(Error::Busy)
                ));
            },
            || false,
        )
        .unwrap();
    assert_eq!(counts, [2, 4, 6, 8, 10, 12]);
    assert_eq!(model.status().unwrap(), Status::Enabled);
    let lease = model.acquire().unwrap();
    assert_eq!(lease.path(), model.path());
    for file in FILES {
        assert_eq!(
            fs::read(lease.path().join(file.name)).unwrap(),
            fixture(file.name).unwrap()
        );
    }
}

#[test]
fn no_publication_on_bad_size_bad_digest_or_transport_failure() {
    let tmp = Scratch::new();
    let model = tmp.model();
    for payload in [b"odd".as_slice(), b"excess!", b"floret"] {
        let result = model.install(
            |name| {
                if name == "seeds.dat" {
                    fixture(name)
                } else {
                    Ok(payload)
                }
            },
            |_| {},
            || false,
        );
        assert!(matches!(result, Err(Error::Verification)));
        assert!(!model.path().exists());
        assert!(!tmp.0.join("store/.partial").exists());
    }
    struct Broken;
    impl Read for Broken {
        fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
            Err(io::ErrorKind::TimedOut.into())
        }
    }
    for fail_open in [true, false] {
        let result = model.install(
            |_| {
                if fail_open {
                    Err(io::ErrorKind::TimedOut.into())
                } else {
                    Ok(Broken)
                }
            },
            |_| {},
            || false,
        );
        assert!(matches!(result, Err(Error::Transport(e)) if e.kind() == io::ErrorKind::TimedOut));
        assert!(!model.path().exists());
        assert!(!tmp.0.join("store/.partial").exists());
    }
}

#[test]
fn cancellation_including_last_chunk_and_stale_stage_recovery() {
    let tmp = Scratch::new();
    let model = tmp.model();
    let stage = tmp.0.join("store/.partial");
    for limit in [0, 2, 12] {
        let count = Cell::new(0);
        let result = model.install(
            |name| fixture(name).map(Slow),
            |n| count.set(n),
            || count.get() >= limit,
        );
        assert!(matches!(result, Err(Error::Cancelled)));
        assert_eq!(count.get(), limit);
        assert!(!model.path().exists());
        assert!(!stage.exists());
    }
    fs::create_dir_all(&stage).unwrap();
    fs::write(stage.join("abandoned"), "old").unwrap();
    install(&model);
    assert!(!model.path().join("abandoned").exists());
    assert!(!stage.exists());
}

#[test]
fn disabling_prevents_new_users_and_removal_waits_for_all_leases() {
    let tmp = Scratch::new();
    let model = tmp.model();
    install(&model);
    let first = model.acquire().unwrap();
    let second = tmp.model().acquire().unwrap().into_file();
    for _ in 0..2 {
        model.set_enabled(false).unwrap();
        assert_eq!(model.status().unwrap(), Status::Disabled);
        assert!(matches!(model.acquire(), Err(Error::Disabled)));
        model
            .install(
                |_| -> io::Result<io::Empty> { panic!("unexpected transfer") },
                |_| unreachable!(),
                || false,
            )
            .unwrap();
        assert_eq!(model.status().unwrap(), Status::Disabled);
    }
    assert!(matches!(model.remove(), Err(Error::Busy)));
    drop(first);
    model.set_enabled(true).unwrap();
    assert_eq!(model.status().unwrap(), Status::Enabled);
    assert!(matches!(model.remove(), Err(Error::Busy)));
    drop(second);
    model.remove().unwrap();
    model.remove().unwrap();
    assert_eq!(model.status().unwrap(), Status::Missing);
}

#[test]
fn detect_and_repair_damage_even_at_unchanged_length() {
    let tmp = Scratch::new();
    let model = tmp.model();
    install(&model);
    let file = model.path().join("flowers.dat");
    fs::write(&file, b"wilted").unwrap();
    assert_eq!(model.status().unwrap(), Status::Enabled);
    assert!(matches!(model.acquire(), Err(Error::Verification)));
    assert_eq!(model.status().unwrap(), Status::Incomplete);
    install(&model);
    drop(model.acquire().unwrap());
    model.set_enabled(false).unwrap();
    fs::write(&file, b"bud").unwrap();
    assert_eq!(model.status().unwrap(), Status::Incomplete);
    assert!(matches!(
        model.install(fixture, |_| {}, || true),
        Err(Error::Cancelled)
    ));
    assert_eq!(fs::read(&file).unwrap(), b"bud");
    install(&model);
    assert_eq!(model.status().unwrap(), Status::Disabled);
    assert_eq!(fs::read(&file).unwrap(), b"bloom!");
}

#[test]
fn adoption_verifies_before_taking_ownership() {
    let tmp = Scratch::new();
    let model = tmp.model();
    fs::create_dir_all(model.path()).unwrap();
    let first = model.path().join(FILES[0].name);
    let second = model.path().join(FILES[1].name);
    fs::write(first, b"sprout").unwrap();
    fs::write(&second, b"broken").unwrap();
    fs::write(model.path().join(".disabled"), []).unwrap();
    assert_eq!(model.status().unwrap(), Status::Incomplete);
    assert!(matches!(model.remove(), Err(Error::NotInstalled)));
    assert!(matches!(
        model.install(fixture, |_| {}, || false),
        Err(Error::NotInstalled)
    ));
    assert!(matches!(model.adopt(), Err(Error::Verification)));
    assert!(!model.path().join(".lock").exists());
    assert_eq!(fs::read(&second).unwrap(), b"broken");
    fs::write(second, b"bloom!").unwrap();
    model.adopt().unwrap();
    model.adopt().unwrap();
    assert_eq!(model.status().unwrap(), Status::Disabled);
    model.set_enabled(true).unwrap();
    drop(model.acquire().unwrap());
    model.remove().unwrap();
}

#[cfg(unix)]
#[test]
fn symlinks_are_not_followed() {
    use std::os::unix::fs::symlink;
    let tmp = Scratch::new();
    let root = tmp.0.join("store");
    let outside = tmp.0.join("elsewhere");
    let model = tmp.model();
    fs::create_dir(&outside).unwrap();
    let sentinel = outside.join("data");
    fs::write(&sentinel, b"sprout").unwrap();
    for path in [
        &root,
        &root.join(".writer"),
        &root.join(".partial"),
        model.path(),
    ] {
        symlink(&outside, path).unwrap();
        assert!(matches!(
            model.install(fixture, |_| {}, || false),
            Err(Error::UnsafePath)
        ));
        assert!(matches!(model.remove(), Err(Error::UnsafePath)));
        fs::remove_file(path).unwrap();
        fs::create_dir_all(&root).unwrap();
    }
    install(&model);
    let data = model.path().join("seeds.dat");
    fs::remove_file(&data).unwrap();
    symlink(&sentinel, &data).unwrap();
    assert!(matches!(model.adopt(), Err(Error::UnsafePath)));
    assert!(matches!(model.acquire(), Err(Error::UnsafePath)));
    model.remove().unwrap();
    assert_eq!(fs::read(sentinel).unwrap(), b"sprout");
}

#[test]
fn lease_excludes_other_process() {
    const CHILD: &str = "TEST_MODEL_LOCK_PATH";
    if let Some(path) = std::env::var_os(CHILD) {
        let file = fs::File::options()
            .read(true)
            .write(true)
            .open(path)
            .unwrap();
        assert!(matches!(file.try_lock(), Err(fs::TryLockError::WouldBlock)));
        return;
    }

    let tmp = Scratch::new();
    let model = tmp.model();
    install(&model);
    let lease = model.acquire().unwrap();
    let result = Command::new(std::env::current_exe().unwrap())
        .args(["--exact", "lease_excludes_other_process"])
        .env(CHILD, lease.path().join(".lock"))
        .output()
        .unwrap();
    assert!(result.status.success(), "{result:?}");
    drop(lease);
    model.remove().unwrap();
}
