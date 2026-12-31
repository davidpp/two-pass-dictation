declare const WASM: string

interface Bridge extends WebAssembly.Exports {
  memory: WebAssembly.Memory
  input(): number
  reset(): void
  update(split: number, total: number, missing: number, finished: number): number
  text(): number
  correction(index: number): number
  issue(): number
}

interface Snapshot {
  preview: string
  refined: string
  missing?: boolean
  finished?: boolean
  note?: string
}

const cafe = 'Meet me at Café Blue at noon'
const walk = 'On marche vers le lac ce soir'
const train = 'Take the night train to Oslo'
const examples: Snapshot[][] = [
  [
    {
      preview: cafe,
      refined: '',
      note: 'The fast preview arrives first. No words have been refined yet.',
    },
    {
      preview: cafe,
      refined: 'Meet me at Café Bloom',
      note: 'The refinement changes “Blue” to “Bloom”. The preview keeps “at noon” in view.',
    },
    {
      preview: cafe + ' tomorrow',
      refined: 'Meet me at Café Bloom',
      note: 'Only the preview grew. The previous highlight clears.',
    },
    { preview: cafe + ' tomorrow', refined: 'Meet me at Café Bloom at noon.', finished: true },
  ],
  [
    { preview: '', refined: 'On marche', missing: true },
    {
      preview: walk,
      refined: 'On marche vers le lac',
      note: 'The language is available again. The preview adds “ce soir” without highlighting the switch.',
    },
    { preview: walk, refined: 'On marche vers le lac ce soir.', finished: true },
  ],
  [
    { preview: 'Paint the sky violet', refined: 'Take the night train' },
    {
      preview: train,
      refined: 'Take the night train',
      note: 'The snapshots now agree. Two-Pass Dictation can keep “to Oslo” from the preview.',
    },
    { preview: train, refined: 'Take the night train.', finished: true },
  ],
]

const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })

function update(wasm: Bridge, step: Snapshot) {
  const preview = encoder.encode(step.preview)
  const refined = encoder.encode(step.refined)
  const input = new Uint8Array(wasm.memory.buffer, wasm.input(), 3072)
  input.set(preview)
  input.set(refined, preview.length)
  const length = wasm.update(
    preview.length,
    preview.length + refined.length,
    Number(Boolean(step.missing)),
    Number(Boolean(step.finished))
  )
  if (length < 0) throw new Error('Invalid UTF-8 snapshot')
  // update may have grown memory; take a fresh view and slice in bytes, not JS characters.
  const bytes = new Uint8Array(wasm.memory.buffer, wasm.text(), length)
  const output = document.createDocumentFragment()
  const ranges: string[] = []
  let cursor = 0
  for (let pair = wasm.correction(0); pair; pair = wasm.correction(ranges.length)) {
    const start = pair >>> 16
    const end = pair & 0xffff
    output.append(decoder.decode(bytes.subarray(cursor, start)))
    const mark = document.createElement('mark')
    mark.textContent = decoder.decode(bytes.subarray(start, end))
    output.append(mark)
    ranges.push(`${start}..${end}`)
    cursor = end
  }
  output.append(decoder.decode(bytes.subarray(cursor)))
  return { output, ranges, issue: wasm.issue(), length }
}

function element<T extends HTMLElement = HTMLElement>(selector: string): T {
  const node = document.querySelector<T>(selector)
  if (!node) throw new Error(selector)
  return node
}

function finalNote(length: number) {
  return length ? 'Final snapshot. Only the refined text remains.' : 'Empty final snapshot. Nothing to send.'
}

function describe(step: Snapshot, issue: number, length: number) {
  if (step.finished) return finalNote(length)
  const fallback = [
    undefined,
    "MissingLanguage: the preview language isn't installed. Only the refined text is shown.",
    'NoAlignment: the snapshots disagree. Only the refined text is shown.',
  ]
  return fallback[issue] ?? step.note ?? 'Snapshot applied. Edit either field to continue this take.'
}

function controls() {
  const example = element<HTMLSelectElement>('#example')
  const preview = element<HTMLTextAreaElement>('#preview')
  const refined = element<HTMLTextAreaElement>('#refined')
  const missing = element<HTMLInputElement>('#missing')
  const back = element<HTMLButtonElement>('#back')
  const next = element<HTMLButtonElement>('#next')
  const form = element<HTMLFormElement>('form')
  return { example, preview, refined, missing, back, next, form }
}

function render(wasm: Bridge, step: Snapshot) {
  const { output, ranges, issue, length } = update(wasm, step)
  element('#text').replaceChildren(output)
  element('#ranges').textContent = ranges.length ? 'Corrected · UTF-8 bytes ' + ranges.join(', ') : 'No corrections'
  element('#note').textContent = describe(step, issue, length)
}

function renderControls(ui: ReturnType<typeof controls>, step: Snapshot, index: number, total: number) {
  const { preview, refined, missing, back, next } = ui
  const final = Boolean(step.finished)
  element('#count').textContent = total ? `${index + 1} / ${total}` : `Snapshot ${index + 1}`
  back.hidden = !total
  next.hidden = !total
  back.disabled = !index
  next.textContent = final ? 'Replay ↻' : 'Next →'
  preview.value = step.preview
  refined.value = step.refined
  missing.checked = Boolean(step.missing)
  preview.disabled = final || missing.checked
  refined.disabled = final
  missing.disabled = final
  element<HTMLButtonElement>('#apply').disabled = final
  element<HTMLButtonElement>('#finish').disabled = final
}

function bindControls(wasm: Bridge) {
  const ui = controls()
  const { example, preview, refined, missing, back, next, form } = ui
  let position = 0
  function show(step: Snapshot, index: number, total: number) {
    position = index
    render(wasm, step)
    renderControls(ui, step, index, total)
  }

  function replay(index: number) {
    wasm.reset()
    const steps = examples[example.selectedIndex] ?? []
    const step = steps[index]
    if (!step) {
      show(
        {
          preview: '',
          refined: '',
          note: 'Start with a preview, then add a refinement on the next snapshot.',
        },
        -1,
        0
      )
      return
    }
    for (const previous of steps.slice(0, index)) update(wasm, previous)
    show(step, index, steps.length)
  }

  function apply(finished: boolean) {
    example.selectedIndex = examples.length
    show({ preview: preview.value, refined: refined.value, missing: missing.checked, finished }, position + 1, 0)
    element('section').focus()
  }

  example.addEventListener('change', () => replay(0))
  back.addEventListener('click', () => replay(position - 1))
  next.addEventListener('click', () =>
    replay(position + 1 === examples[example.selectedIndex]?.length ? 0 : position + 1)
  )
  missing.addEventListener('change', () => {
    preview.disabled = missing.checked
  })
  element('#clear').addEventListener('click', () => {
    example.selectedIndex = examples.length
    replay(0)
    preview.focus()
  })
  form.addEventListener('submit', event => {
    event.preventDefault()
    apply(false)
  })
  element('#finish').addEventListener('click', () => apply(true))
  example.selectedIndex = 0
  replay(1)
  element('#error').hidden = true
  element('#demo').hidden = false
}

async function load() {
  const bytes = Uint8Array.from(atob(WASM), char => char.charCodeAt(0))
  const { instance } = await WebAssembly.instantiate(bytes)
  bindControls(instance.exports as Bridge)
}

load().catch(() => {
  element('#error').textContent =
    'Could not start Two-Pass Dictation. Open this file in a browser with WebAssembly enabled.'
})
