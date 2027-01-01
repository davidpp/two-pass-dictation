//! Blocking model operations. No JNI reference or file lease escapes the call.
use jni::{
    JNIEnv,
    objects::{JByteArray, JObject, JObjectArray, JString},
};
use std::{
    cell::RefCell,
    io::{self, Read},
};
use two_pass_dictation_models::{Manifest, Model, ModelFile, Status};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_davidpp_twopassdictation_models_ModelStore_runStore(
    mut env: JNIEnv,
    _store: JObject,
    manifest: JObjectArray,
    operation: JString,
    callbacks: JObject,
) -> i32 {
    match run(&mut env, manifest, operation, &callbacks) {
        Ok(status) => status,
        Err(error) => {
            if !env.exception_check().unwrap_or(true) {
                let _ = env.throw_new("java/io/IOException", error.to_string());
            }
            -1
        }
    }
}

fn run(
    env: &mut JNIEnv,
    manifest: JObjectArray,
    operation: JString,
    callbacks: &JObject,
) -> Result<i32> {
    let op: String = env.get_string(&operation)?.into();
    let mut items = Vec::<String>::new();
    for i in 0..env.get_array_length(&manifest)? {
        let item = env.get_object_array_element(&manifest, i)?;
        let item = env.auto_local(JString::from(item));
        items.push(env.get_string(&item)?.into());
    }
    let [root, revision, entries @ ..] = items.as_slice() else {
        return Err("Missing model manifest".into());
    };
    let (triples, []) = entries.as_chunks::<3>() else {
        return Err("Incomplete model manifest".into());
    };
    let files = triples
        .iter()
        .map(|entry| {
            Ok(ModelFile {
                name: &entry[0],
                size: entry[1].parse()?,
                sha256: &entry[2],
            })
        })
        .collect::<Result<Vec<_>>>()?;
    let model = Model::new(
        root,
        Manifest {
            revision,
            files: &files,
        },
    )?;
    match op.as_str() {
        "status" => {
            return Ok(match model.status()? {
                Status::Missing => 0,
                Status::Incomplete => 1,
                Status::Disabled => 2,
                Status::Enabled => 3,
            });
        }
        "adopt" => model.adopt()?,
        "enable" | "disable" => model.set_enabled(op == "enable")?,
        "remove" => model.remove()?,
        "use" => {
            let _lease = model.acquire()?;
            env.call_method(callbacks, "useDirectory", "()V", &[])?;
        }
        "install" => {
            let bridge = Bridge {
                env: RefCell::new(env),
                callbacks,
            };
            model.install(
                |name| bridge.open(name),
                |bytes| bridge.progress(bytes),
                || bridge.cancelled(),
            )?;
        }
        _ => return Err("Unknown model operation".into()),
    }
    Ok(0)
}

struct Bridge<'a, 'local, 'obj> {
    env: RefCell<&'a mut JNIEnv<'local>>,
    callbacks: &'a JObject<'obj>,
}

impl Bridge<'_, '_, '_> {
    fn open(&self, name: &str) -> io::Result<&Self> {
        let mut env = self.env.borrow_mut();
        let name = env.new_string(name).map_err(io::Error::other)?;
        let name = env.auto_local(name);
        env.call_method(
            self.callbacks,
            "open",
            "(Ljava/lang/String;)V",
            &[(&*name).into()],
        )
        .map_err(io::Error::other)?;
        Ok(self)
    }

    fn progress(&self, bytes: u64) {
        let mut env = self.env.borrow_mut();
        if !env.exception_check().unwrap_or(true) {
            let _ = env.call_method(self.callbacks, "progress", "(J)V", &[(bytes as i64).into()]);
        }
    }

    fn cancelled(&self) -> bool {
        let mut env = self.env.borrow_mut();
        env.exception_check().unwrap_or(true)
            || env
                .call_method(self.callbacks, "cancelled", "()Z", &[])
                .and_then(|v| v.z())
                .unwrap_or(true)
    }
}

impl Read for &Bridge<'_, '_, '_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        let mut env = self.env.borrow_mut();
        let array = env
            .call_method(
                self.callbacks,
                "read",
                "(I)[B",
                &[(buf.len() as i32).into()],
            )
            .and_then(|v| v.l())
            .map_err(io::Error::other)?;
        if array.is_null() {
            return Ok(0);
        }
        let array = env.auto_local(JByteArray::from(array));
        let bytes = env.convert_byte_array(&*array).map_err(io::Error::other)?;
        let target = buf
            .get_mut(..bytes.len())
            .ok_or_else(|| io::Error::other("Oversized read"))?;
        target.copy_from_slice(&bytes);
        Ok(bytes.len())
    }
}
