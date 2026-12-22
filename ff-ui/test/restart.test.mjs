import {after, before, test} from "node:test"
import assert from "node:assert/strict"
import {closeBrowser, deleteStack, goto, openPage, requireUi, seedStack} from "./harness.mjs"

const ID = "e2e-restart"

let page

before(async () => {
  if (await requireUi()) {
    page = await openPage()
    await deleteStack(ID)
    await seedStack({
      id: ID,
      services: {
        app: {
          image: "docker.io/library/alpine:latest",
          command: ["/bin/sh", "-c", "sleep 60"],
        },
      },
    })
  }
})

after(async () => {
  if (page) {
    await deleteStack(ID)
    await closeBrowser()
  }
})

const waitForRestartSelect = (page) =>
  page.waitForFunction(() => {
    const el = document.querySelector(".ff-panel select")
    return el && [...el.options].some(o => o.value === "" && /unset \(no restart\)/.test(o.textContent))
  }, {timeout: 10000})

const setSelect = (page, value) => page.evaluate((v) => {
  const el = document.querySelector(".ff-panel select")
  const set = Object.getOwnPropertyDescriptor(window.HTMLSelectElement.prototype, "value").set
  set.call(el, v)
  el.dispatchEvent(new Event("change", {bubbles: true}))
}, value)

const waitForYaml = (page, hasRestart) => page.waitForFunction((want) => {
  const text = document.querySelector(".ff-yaml")?.value || ""
  const present = /^\s*restart:/m.test(text)
  return want ? present : !present
}, {timeout: 5000}, hasRestart)

test("displays an explicit unset restart state and maps it to YAML", async () => {
  if (!page) return
  await goto(page, `/stack/${ID}/edit`)
  await waitForRestartSelect(page)

  const initial = await page.evaluate(() => {
    const el = document.querySelector(".ff-panel select")
    return {
      value: el.value,
      label: [...el.options].find(o => o.value === el.value)?.textContent.trim(),
      hasUnset: [...el.options].some(o => o.value === "" && /unset \(no restart\)/.test(o.textContent)),
    }
  })
  assert.equal(initial.value, "", "omitted restart should display as unset")
  assert.equal(initial.label, "unset (no restart)")
  assert.equal(initial.hasUnset, true, "missing explicit unset option")

  const yaml0 = await page.$eval(".ff-yaml", el => el.value)
  assert.doesNotMatch(yaml0, /^\s*restart:/m, "omitted restart should stay omitted")

  await setSelect(page, "always")
  await waitForYaml(page, true)
  const yaml1 = await page.$eval(".ff-yaml", el => el.value)
  assert.match(yaml1, /^\s*restart: always$/m)

  await setSelect(page, "")
  await waitForYaml(page, false)
  const yaml2 = await page.$eval(".ff-yaml", el => el.value)
  assert.doesNotMatch(yaml2, /^\s*restart:/m, "selecting unset should remove restart")
})

test("new stacks still preselect unless-stopped explicitly", async () => {
  if (!page) return
  await goto(page, "/stack/new")
  await waitForRestartSelect(page)
  const value = await page.$eval(".ff-panel select", el => el.value)
  assert.equal(value, "unless-stopped")
  const yaml = await page.$eval(".ff-yaml", el => el.value)
  assert.match(yaml, /^\s*restart: unless-stopped$/m)
})

test("reports no console errors on the restart editor", async () => {
  if (!page) return
  page.errors.length = 0
  await goto(page, `/stack/${ID}/edit`)
  await waitForRestartSelect(page)
  assert.deepEqual(page.errors, [])
})
