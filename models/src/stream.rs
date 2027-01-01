use crate::{Error, ModelFile};
use sha2::{Digest, Sha256};
use std::io::{self, Read};

pub(super) fn checkpoint(cancelled: &mut impl FnMut() -> bool) -> Result<(), Error> {
    if cancelled() {
        Err(Error::Cancelled)
    } else {
        Ok(())
    }
}

// Hash exactly the bytes delivered to the sink. Probe for one extra byte even
// when the expected size has been reached, without writing any surplus.
pub(super) fn verify(
    file: &ModelFile<'_>,
    mut source: impl Read,
    read_error: fn(io::Error) -> Error,
    cancelled: &mut impl FnMut() -> bool,
    mut consume: impl FnMut(&[u8]) -> Result<(), Error>,
) -> Result<(), Error> {
    let mut hash = Sha256::new();
    let mut remaining = file.size;
    let mut buffer = vec![0; 64 * 1024];
    loop {
        checkpoint(cancelled)?;
        let limit = remaining.saturating_add(1).min(buffer.len() as u64) as usize;
        let read = source.read(&mut buffer[..limit]);
        checkpoint(cancelled)?;
        let count = match read {
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            other => other.map_err(read_error)?,
        };
        if count == 0 {
            break;
        }
        remaining = remaining
            .checked_sub(count as u64)
            .ok_or(Error::Verification)?;
        let chunk = &buffer[..count];
        hash.update(chunk);
        consume(chunk)?;
    }
    // Validation guarantees 64 ASCII hex digits.
    let matches = hash
        .finalize()
        .iter()
        .enumerate()
        .all(|(i, &byte)| u8::from_str_radix(&file.sha256[i * 2..i * 2 + 2], 16) == Ok(byte));
    if remaining != 0 || !matches {
        return Err(Error::Verification);
    }
    Ok(())
}
