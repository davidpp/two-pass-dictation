//! One blocking call per recording: the state never escapes this worker. No
//! native handles for the host to destroy, and no JNI references per frame
//! retained across calls.
use jni::sys::jboolean;
use jni::{
    JNIEnv,
    errors::Result,
    objects::{JObject, JShortArray, JString},
};
use two_pass_dictation::{Dictation, Preview, PreviewIssue, Transcript};

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_davidpp_twopassdictation_Pass_stream(
    mut env: JNIEnv,
    worker: JObject,
) {
    if stream(&mut env, &worker).is_err() && !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/lang/IllegalStateException", "Speech worker failed");
    }
}

fn stream(env: &mut JNIEnv, worker: &JObject) -> Result<()> {
    let mut session = Dictation::default();
    loop {
        let block: Option<(Vec<i16>, bool)> = env.with_local_frame(6, |env| -> Result<_> {
            let frame = env.call_method(worker, "next", "()[S", &[])?.l()?;
            if frame.is_null() {
                return Ok(None);
            }
            let frame = JShortArray::from(frame);
            let mut data = vec![0; env.get_array_length(&frame)? as usize];
            env.get_short_array_region(&frame, 0, &mut data)?;
            let caught_up = env.call_method(worker, "caughtUp", "()Z", &[])?.z()?;
            Ok(Some((data, caught_up)))
        })?;
        let Some((samples, preview)) = block else {
            return Ok(());
        };
        let decode = |pcm: &[i16]| -> Result<String> {
            env.with_local_frame(6, |env| {
                let input = env.new_short_array(pcm.len() as i32)?;
                env.set_short_array_region(&input, 0, pcm)?;
                let result = env
                    .call_method(
                        worker,
                        "decode",
                        "([S)Ljava/lang/String;",
                        &[(&input).into()],
                    )?
                    .l()?;
                let text = JString::from(result);
                Ok(env.get_string(&text)?.into())
            })
        };
        let done = samples.is_empty();
        let revision = if done {
            Some(std::mem::take(&mut session).finish(decode)?)
        } else {
            session.feed(&samples, preview, decode)?
        };
        if let Some(text) = revision {
            env.with_local_frame(4, |env| -> Result<()> {
                let words = env.new_string(text)?;
                env.call_method(
                    worker,
                    "publish",
                    "(Ljava/lang/String;Z)V",
                    &[(&words).into(), done.into()],
                )?;
                Ok(())
            })?;
        }
        if done {
            return Ok(());
        }
    }
}

// Only the preceding pair affects highlights. Recompute it rather than hand
// Kotlin a native pointer or keep a process-wide table of live transcripts.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_davidpp_twopassdictation_Transcript_combine<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    old_words: JString<'local>,
    old_refined: JString<'local>,
    words: JString<'local>,
    refined: JString<'local>,
    finished: jboolean,
) -> JObject<'local> {
    let build = || -> Result<JObject<'local>> {
        let mut take = Transcript::default();
        for (words, refined, done) in [
            (old_words, old_refined, false),
            (words, refined, finished != 0),
        ] {
            let words: Option<String> = if words.is_null() {
                None
            } else {
                Some(env.get_string(&words)?.into())
            };
            let preview = match words.as_deref() {
                Some(text) => Preview::Words(text),
                None => Preview::Unavailable(PreviewIssue::Unavailable),
            };
            let refined: String = env.get_string(&refined)?.into();
            take.update(preview, &refined, done);
        }
        let mut byte = 0;
        let mut units = 0;
        let mut offsets = Vec::with_capacity(take.corrected.len() * 2);
        for range in take.corrected {
            for end in [range.start, range.end] {
                units += take.text[byte..end].encode_utf16().count();
                offsets.push(units as i32);
                byte = end;
            }
        }
        let bounds = env.new_int_array(offsets.len() as i32)?;
        env.set_int_array_region(&bounds, 0, &offsets)?;
        let text = env.new_string(take.text)?;
        env.new_object(
            "io/github/davidpp/twopassdictation/Transcript$Snapshot",
            "(Ljava/lang/String;[IZ)V",
            &[
                (&text).into(),
                (&bounds).into(),
                take.issue.is_some().into(),
            ],
        )
    };
    build().unwrap_or_else(|_| {
        if !env.exception_check().unwrap_or(true) {
            let _ = env.throw_new(
                "java/lang/IllegalStateException",
                "Transcript update failed",
            );
        }
        JObject::null()
    })
}
