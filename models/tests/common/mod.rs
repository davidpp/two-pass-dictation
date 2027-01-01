use std::fs;
use std::io;
use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};
use two_pass_dictation_models::{Manifest, Model, ModelFile};

pub const FILES: &[ModelFile<'_>] = &[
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
pub const MANIFEST: Manifest<'_> = Manifest {
    revision: "spring-1.0",
    files: FILES,
};

pub struct Scratch(pub PathBuf);

impl Scratch {
    pub fn new() -> Self {
        static NEXT: AtomicUsize = AtomicUsize::new(0);
        let path = std::env::temp_dir().join(format!(
            "model-store-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&path).unwrap();
        Self(path)
    }

    pub fn model(&self) -> Model<'static> {
        Model::new(self.0.join("store"), MANIFEST).unwrap()
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        fs::remove_dir_all(&self.0).unwrap();
    }
}

pub fn fixture(name: &str) -> io::Result<&'static [u8]> {
    match name {
        "seeds.dat" => Ok(b"sprout"),
        "flowers.dat" => Ok(b"bloom!"),
        _ => panic!("unexpected filename"),
    }
}

pub fn install(model: &Model<'_>) {
    model.install(fixture, |_| {}, || false).unwrap();
}
