import { $ } from 'bun'

const target = 'wasm32-unknown-unknown'
// Panic locations must not disclose the build directory in the distributed binary.
const remap = `--remap-path-prefix=${process.cwd()}=.`
await $`CARGO_ENCODED_RUSTFLAGS=${remap} cargo build --locked --release --target ${target} --manifest-path web/Cargo.toml --target-dir web/target`
const binary = Bun.file(`web/target/${target}/release/two_pass_dictation_web.wasm`)
const bundle = await Bun.build({
  entrypoints: ['web/demo.ts'],
  target: 'browser',
  minify: true,
  define: { WASM: JSON.stringify(Buffer.from(await binary.arrayBuffer()).toString('base64')) },
})

const [script] = bundle.outputs
if (!bundle.success || !script) throw new AggregateError(bundle.logs, 'Browser build failed')
const template = await Bun.file('web/index.html').text()
const css = await Bun.file('web/style.css').text()
const js = await script.text()
await Bun.write(
  'build/two-pass-dictation.html',
  template.replace('/* styles */', () => css).replace('/* demo */', () => js)
)
