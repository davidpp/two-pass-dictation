// Isolate process creation: on Unix a concurrent spawn can briefly inherit
// other tests' file locks between fork and exec, even with close-on-exec.
mod common;

use common::{Scratch, install};
use std::fs;
use std::process::Command;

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
