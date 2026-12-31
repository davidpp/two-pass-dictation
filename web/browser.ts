import assert from 'node:assert/strict'
import { pathToFileURL } from 'node:url'
import { chromium, type Page } from 'playwright'

const url = pathToFileURL(import.meta.dir + '/../build/two-pass-dictation.html').href

async function wordCorrection(page: Page) {
  const text = page.locator('#text')
  assert.equal(await text.textContent(), 'Meet me at Café Bloom at noon')
  assert.equal(await text.locator('mark').textContent(), 'Bloom')
  assert.equal(await page.locator('#ranges').textContent(), 'Corrected · UTF-8 bytes 17..22')
  await page.click('#back')
  assert.equal(await text.textContent(), 'Meet me at Café Blue at noon')
  await page.click('#next')
  await page.click('#next')
  assert.equal(await text.locator('mark').count(), 0)
  await page.click('#next')
  assert.equal(await text.textContent(), 'Meet me at Café Bloom at noon.')
  assert.equal(await page.isDisabled('#apply'), true)
  await page.click('#next')
  assert.equal(await page.isEnabled('#apply'), true)
}

async function fallbacks(page: Page) {
  await page.selectOption('#example', { index: 1 })
  assert.match(await page.innerText('#note'), /MissingLanguage/)
  assert.equal(await page.isDisabled('#preview'), true)
  await page.click('#next')
  assert.equal(await page.innerText('#text'), 'On marche vers le lac ce soir')
  assert.equal(await page.locator('mark').count(), 0)
  await page.selectOption('#example', { index: 2 })
  assert.match(await page.innerText('#note'), /NoAlignment/)
  assert.equal(await page.innerText('#text'), 'Take the night train')
  await page.click('#next')
  assert.equal(await page.innerText('#text'), 'Take the night train to Oslo')
}

async function customTake(page: Page) {
  await page.click('#clear')
  await page.fill('#preview', '🚀 café open on moon')
  await page.click('#apply')
  await page.fill('#refined', '🚀 café opens')
  await page.click('#apply')
  assert.equal(await page.innerText('#text'), '🚀 café opens on moon')
  assert.equal(await page.innerText('mark'), 'opens')
  await page.check('#missing')
  await page.fill('#refined', '<b>fiction</b>')
  await page.click('#apply')
  assert.equal(await page.locator('#text').textContent(), '<b>fiction</b>')
  assert.equal(await page.locator('#text b').count(), 0)
  await page.fill('#refined', '')
  await page.click('#finish')
  assert.equal(await page.locator('#text').textContent(), '')
  assert.equal(await page.isDisabled('#finish'), true)
  await page.click('#clear')
  assert.equal(await page.isEnabled('#preview'), true)
}

const browser = await chromium.launch()
try {
  for (const width of [375, 1000]) {
    const page = await browser.newPage({ offline: true, viewport: { width, height: 900 }, reducedMotion: 'reduce' })
    page.setDefaultTimeout(5000)
    const problems: string[] = []
    page.on('pageerror', error => problems.push(error.message))
    page.on('request', request => {
      if (request.url() !== url) problems.push(request.url())
    })
    await page.goto(url)
    await page.waitForSelector('#demo')
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth))
    await page.screenshot({ path: 'build/demo-' + width + '.png', fullPage: true })
    await wordCorrection(page)
    await fallbacks(page)
    await customTake(page)
    assert.deepEqual(problems, [])
    await page.close()
    console.log('Offline transcript checks passed at ' + width + 'px')
  }
} finally {
  await browser.close()
}
