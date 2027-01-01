use crate::stream::{checkpoint, verify};
use crate::{Error, Lease, Model, Status};
use std::fs::{self, File, Metadata, TryLockError};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};

impl Model<'_> {
    /// Check file types, lengths and markers without hashing or creating anything.
    /// A concurrent change can make this snapshot stale.
    pub fn status(&self) -> Result<Status, Error> {
        if !directory(&self.root)? || !directory(&self.path)? {
            return Ok(Status::Missing);
        }
        if regular(&self.path.join(".lock"))?.is_none()
            || regular(&self.path.join(".damaged"))?.is_some()
            || !self.complete()?
        {
            return Ok(Status::Incomplete);
        }
        if self.disabled()? {
            Ok(Status::Disabled)
        } else {
            Ok(Status::Enabled)
        }
    }

    /// Take a shared lock and recheck all hashes. A digest mismatch marks the
    /// installation incomplete. Keep the lease through the last decoder access.
    pub fn acquire(&self) -> Result<Lease, Error> {
        if !directory(&self.root)? {
            return Err(Error::NotInstalled);
        }
        // Pin the directory entry until the revision lock is held. Otherwise
        // removal and reinstall could leave us locking an unlinked file.
        let gate = self.gate(true)?;
        self.require_enabled_or_disabled(true)?;
        let lock = self.revision_lock(true)?;
        drop(gate);
        self.verify_existing(&mut || false)?;
        Ok(Lease {
            path: self.path.clone(),
            lock,
        })
    }

    /// Enable or disable a complete installation without transferring any bytes.
    /// Disabling prevents new leases but does not revoke existing ones.
    pub fn set_enabled(&self, enabled: bool) -> Result<(), Error> {
        let _writer = self.gate(false)?;
        self.require_enabled_or_disabled(false)?;
        if self.disabled()? == enabled {
            let marker = self.path.join(".disabled");
            if enabled {
                fs::remove_file(marker)?;
            } else {
                File::create_new(marker)?;
            }
        }
        Ok(())
    }

    /// Verify manually provisioned regular files at [`Model::path`] and register
    /// them in place. The entire revision directory becomes managed, including
    /// any extra files. Does not enable a disabled revision.
    pub fn adopt(&self) -> Result<(), Error> {
        let _writer = self.gate(false)?;
        if !directory(&self.path)? || !self.complete()? {
            return Err(Error::NotInstalled);
        }
        self.disabled()?;
        let damaged = self.path.join(".damaged");
        let marked = regular(&damaged)?.is_some();
        let lock = self.path.join(".lock");
        let managed = regular(&lock)?.is_some();
        self.verify_existing(&mut || false)?;
        if !managed {
            File::create_new(lock)?;
        }
        if marked {
            fs::remove_file(damaged)?;
        }
        Ok(())
    }

    /// Install or repair this revision. Reuse matching bytes without transport,
    /// preserving the disabled flag. Unmanaged directories must be adopted first.
    ///
    /// `open` provides one blocking reader per filename. `progress` receives
    /// cumulative bytes written, not an indication of success. Cancellation is
    /// cooperative; the host must bound blocking transport calls. Publication
    /// occurs only after verification and the last cancellation check.
    pub fn install<R: Read>(
        &self,
        mut open: impl FnMut(&str) -> io::Result<R>,
        mut progress: impl FnMut(u64),
        mut cancelled: impl FnMut() -> bool,
    ) -> Result<(), Error> {
        checkpoint(&mut cancelled)?;
        let _writer = self.gate(false)?;
        let stage = self.root.join(".partial");
        clear(&stage)?;
        let exists = directory(&self.path)?;
        let mut disabled = false;
        let mut replacing = None;
        if exists {
            disabled = self.disabled()?;
            if matches!(self.status()?, Status::Enabled | Status::Disabled) {
                match self.verify_existing(&mut cancelled) {
                    Ok(()) => return Ok(()),
                    Err(Error::Verification) => (),
                    Err(error) => return Err(error),
                }
            }
            replacing = Some(self.revision_lock(false)?);
        }

        fs::create_dir(&stage)?;
        let _cleanup = Staging(stage.clone());
        let mut written = 0;
        for file in self.manifest.files {
            checkpoint(&mut cancelled)?;
            let input = open(file.name);
            checkpoint(&mut cancelled)?;
            let mut output = File::create_new(stage.join(file.name))?;
            verify(
                file,
                input.map_err(Error::Transport)?,
                Error::Transport,
                &mut cancelled,
                |chunk| {
                    output.write_all(chunk)?;
                    written += chunk.len() as u64;
                    progress(written);
                    Ok(())
                },
            )?;
            output.sync_all()?;
        }
        if disabled {
            File::create_new(stage.join(".disabled"))?;
        }
        File::create_new(stage.join(".lock"))?;
        checkpoint(&mut cancelled)?;
        if replacing.is_some() {
            // Only damaged revisions reach this point. Never clear a usable
            // installation to make room for an unverified replacement.
            fs::remove_dir_all(&self.path)?;
        }
        fs::rename(&stage, &self.path)?;
        Ok(())
    }

    /// Remove a managed revision and any stale staging directory. Missing is
    /// success. Fails with [`Error::Busy`] if a decoder still has a lease.
    pub fn remove(&self) -> Result<(), Error> {
        if !directory(&self.root)? {
            return Ok(());
        }
        let _writer = self.gate(false)?;
        let stage = self.root.join(".partial");
        clear(&stage)?;
        if directory(&self.path)? {
            let _exclusive = self.revision_lock(false)?;
            fs::rename(&self.path, &stage)?;
            fs::remove_dir_all(stage)?;
        }
        Ok(())
    }

    fn gate(&self, shared: bool) -> Result<File, Error> {
        if !directory(&self.root)? {
            fs::create_dir_all(&self.root)?;
        }
        let path = self.root.join(".writer");
        regular(&path)?;
        let file = File::options()
            .read(true)
            .write(true)
            .create(true)
            .truncate(false)
            .open(path)?;
        lock(file, shared)
    }

    fn revision_lock(&self, shared: bool) -> Result<File, Error> {
        let path = self.path.join(".lock");
        regular(&path)?.ok_or(Error::NotInstalled)?;
        lock(
            File::options().read(true).write(!shared).open(path)?,
            shared,
        )
    }

    fn disabled(&self) -> Result<bool, Error> {
        Ok(regular(&self.path.join(".disabled"))?.is_some())
    }

    fn require_enabled_or_disabled(&self, require_enabled: bool) -> Result<(), Error> {
        match self.status()? {
            Status::Missing | Status::Incomplete => Err(Error::NotInstalled),
            Status::Disabled if require_enabled => Err(Error::Disabled),
            _ => Ok(()),
        }
    }

    fn complete(&self) -> Result<bool, Error> {
        for file in self.manifest.files {
            if regular(&self.path.join(file.name))?.is_none_or(|m| m.len() != file.size) {
                return Ok(false);
            }
        }
        Ok(true)
    }

    fn verify_existing(&self, cancelled: &mut impl FnMut() -> bool) -> Result<(), Error> {
        for file in self.manifest.files {
            let input = File::open(self.path.join(file.name))?;
            if let Err(error) = verify(file, input, Error::Io, cancelled, |_| Ok(())) {
                if matches!(error, Error::Verification) {
                    let marker = self.path.join(".damaged");
                    match File::create_new(marker) {
                        Ok(_) => (),
                        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => (),
                        Err(e) => return Err(e.into()),
                    }
                }
                return Err(error);
            }
        }
        Ok(())
    }
}

fn lock(file: File, shared: bool) -> Result<File, Error> {
    let result = if shared {
        file.try_lock_shared()
    } else {
        file.try_lock()
    };
    match result {
        Ok(()) => Ok(file),
        Err(TryLockError::WouldBlock) => Err(Error::Busy),
        Err(TryLockError::Error(e)) => Err(e.into()),
    }
}

fn checked(path: &Path, expected: fn(&Metadata) -> bool) -> Result<Option<Metadata>, Error> {
    match fs::symlink_metadata(path) {
        Ok(meta) if expected(&meta) => Ok(Some(meta)),
        Ok(_) => Err(Error::UnsafePath),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e.into()),
    }
}

fn regular(path: &Path) -> Result<Option<Metadata>, Error> {
    checked(path, Metadata::is_file)
}

fn directory(path: &Path) -> Result<bool, Error> {
    Ok(checked(path, Metadata::is_dir)?.is_some())
}

fn clear(path: &Path) -> Result<(), Error> {
    if directory(path)? {
        fs::remove_dir_all(path)?;
    }
    Ok(())
}

struct Staging(PathBuf);

impl Drop for Staging {
    fn drop(&mut self) {
        // Preserve the original failure. A later install/remove retries cleanup.
        let _ = fs::remove_dir_all(&self.0);
    }
}
