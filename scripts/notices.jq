# cargo-about falls back to a template for three crates without packaged
# MIT files. Keep their actual copyright lines adjacent to the grant.
def attribution($name):
  if $name == "cesu8" then "Copyright 2012-2014 The Rust Project Developers and Eric Kidd."
  elif $name == "jni-sys-macros" then "Copyright (c) 2015 The rust-jni-sys Developers"
  elif ($name == "two-pass-dictation-jni" or $name == "dictation-models-jni" or $name == "two-pass-dictation-models") then "Copyright (c) 2026 David Paquet"
  else error("Review missing MIT attribution for " + $name) end;
.licenses[] as $license
| $license.used_by[].crate as $pkg
| "\($pkg.name) \($pkg.version) (\($license.id))\n\n" +
  (if $license.text | contains("<year> <copyright holders>")
   then $license.text | sub("Copyright \\(c\\) <year> <copyright holders>"; attribution($pkg.name))
   else $license.text end) + "\n"
