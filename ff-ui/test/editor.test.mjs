import {after, before, test} from "node:test"
import assert from "node:assert/strict"
import {closeBrowser, exists, goto, openPage, requireUi, text} from "./harness.mjs"

let page

before(async () => {
  if (await requireUi()) page = await openPage()
})

after(async () => closeBrowser())

test("shows a Stack id field on the new-stack editor", async () => {
  if (!page) return
  await goto(page, "/stack/new")
  assert.ok(await exists(page, "input.ff-input"), "stack id input missing")
  assert.match(await text(page, "body"), /Stack id/)
})

test("blocks saving an invalid stack id and shows a validation error", async () => {
  if (!page) return
  await goto(page, "/stack/new")
  const input = await page.$("input.ff-input")
  await input.click({clickCount: 3})
  await input.type("Bad Id!")
  await page.evaluate(() =>
    [...document.querySelectorAll("button")].find((b) => b.textContent.trim() === "Save").click())
  await page.waitForSelector(".ff-error", {timeout: 5000})
  assert.match(await text(page, ".ff-error"), /id/i)
  assert.ok(page.url().includes("/stack/new"), "should not navigate on invalid id")
})

test("blocks saving invalid service names client-side", async () => {
  if (!page) return
  await goto(page, "/stack/new")
  await page.evaluate(() => {
    const id = document.querySelector('input[placeholder="my-stack"]')
    const set = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, "value").set
    set.call(id, "bad-svc-check")
    id.dispatchEvent(new Event("input", {bubbles: true}))
    const name = document.querySelector(".ff-service-name")
    set.call(name, "../escape")
    name.dispatchEvent(new Event("input", {bubbles: true}))
  })
  await page.waitForFunction(() =>
    (document.querySelector(".ff-yaml")?.value || "").includes("../escape"), {timeout: 5000})
  await page.evaluate(() =>
    [...document.querySelectorAll("button")].find((b) => b.textContent.trim() === "Save").click())
  await page.waitForSelector(".ff-error", {timeout: 5000})
  assert.match(await text(page, ".ff-error"), /Invalid service name/)
  assert.ok(page.url().includes("/stack/new"), "should not navigate on invalid service name")
})

test("blocks saving duplicate service names before save", async () => {
  if (!page) return
  await goto(page, "/stack/new")
  await page.evaluate(() => {
    const id = document.querySelector('input[placeholder="my-stack"]')
    const set = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, "value").set
    set.call(id, "dup-svc-check")
    id.dispatchEvent(new Event("input", {bubbles: true}))
    const add = [...document.querySelectorAll("button")].find((b) => b.textContent.trim() === "+ Add service")
    add.click()
  })
  await page.waitForFunction(() => document.querySelectorAll(".ff-service-name").length === 2, {timeout: 5000})
  await page.evaluate(() => {
    const names = document.querySelectorAll(".ff-service-name")
    const set = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, "value").set
    set.call(names[1], "app")
    names[1].dispatchEvent(new Event("input", {bubbles: true}))
  })
  await page.waitForFunction(() =>
    !(document.querySelector(".ff-yaml")?.value || "").includes("service-2"), {timeout: 5000})
  await page.evaluate(() =>
    [...document.querySelectorAll("button")].find((b) => b.textContent.trim() === "Save").click())
  await page.waitForSelector(".ff-error", {timeout: 5000})
  assert.match(await text(page, ".ff-error"), /Duplicate service name/)
  assert.ok(page.url().includes("/stack/new"), "should not navigate on duplicate service name")
})

test("blocks saving an empty service name", async () => {
  if (!page) return
  await goto(page, "/stack/new")
  await page.evaluate(() => {
    const id = document.querySelector('input[placeholder="my-stack"]')
    const set = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, "value").set
    set.call(id, "empty-svc-check")
    id.dispatchEvent(new Event("input", {bubbles: true}))
    const name = document.querySelector(".ff-service-name")
    set.call(name, "   ")
    name.dispatchEvent(new Event("input", {bubbles: true}))
  })
  await page.waitForFunction(() =>
    !(document.querySelector(".ff-yaml")?.value || "").includes("\n  app:"), {timeout: 5000})
  await page.evaluate(() =>
    [...document.querySelectorAll("button")].find((b) => b.textContent.trim() === "Save").click())
  await page.waitForSelector(".ff-error", {timeout: 5000})
  assert.match(await text(page, ".ff-error"), /cannot be empty/)
  assert.ok(page.url().includes("/stack/new"), "should not navigate on empty service name")
})

test("surfaces a backend rejection as an error toast", async () => {
  if (!page) return
  await goto(page, "/stack/new")
  // An unknown bridge passes client validation but is rejected by the API (400 + RvValidation).
  await page.evaluate(() => {
    const ta = document.querySelector(".ff-yaml")
    const set = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, "value").set
    set.call(ta, "id: e2e-toast\nbridge: nope0\nservices:\n  app:\n    image: docker.io/library/alpine:latest\n")
    ta.dispatchEvent(new Event("input", {bubbles: true}))
  })
  await page.waitForFunction(() =>
    document.querySelector("#stack-id")?.value === "e2e-toast", {timeout: 5000})
  await page.evaluate(() =>
    [...document.querySelectorAll("button")].find((b) => b.textContent.trim() === "Save").click())
  await page.waitForSelector(".ff-toast--error", {timeout: 5000})
  assert.match(await text(page, ".ff-toast"), /[Uu]nknown Linux bridge 'nope0'/)
})

test("rejects a malformed service image from the backend with a mapped message", async () => {
  if (!page) return
  await goto(page, "/stack/new")
  // A syntactically invalid image passes the client form but fails yavi on the server.
  await page.evaluate(() => {
    const ta = document.querySelector(".ff-yaml")
    const set = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, "value").set
    set.call(ta, "id: e2e-bad-image\nservices:\n  app:\n    image: Not An Image\n")
    ta.dispatchEvent(new Event("input", {bubbles: true}))
  })
  await page.waitForFunction(() =>
    document.querySelector("#stack-id")?.value === "e2e-bad-image", {timeout: 5000})
  await page.evaluate(() =>
    [...document.querySelectorAll("button")].find((b) => b.textContent.trim() === "Save").click())
  await page.waitForSelector(".ff-toast--error", {timeout: 5000})
  assert.match(await text(page, ".ff-toast"), /not a valid image reference/)
})

test("keeps the YAML editor and the form fields in sync (both directions)", async () => {
  if (!page) return
  await goto(page, "/stack/new")

  // form -> yaml
  await page.evaluate(() => {
    const el = document.querySelector(".ff-panel input[list='ff-images']")
    const set = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, "value").set
    set.call(el, "docker.io/library/busybox:latest")
    el.dispatchEvent(new Event("input", {bubbles: true}))
  })
  await page.waitForFunction(() =>
    (document.querySelector(".ff-yaml")?.value || "").includes("busybox:latest"), {timeout: 5000})
  const yaml1 = await page.$eval(".ff-yaml", (el) => el.value)
  assert.match(yaml1, /busybox:latest/)

  // yaml -> form
  await page.evaluate(() => {
    const ta = document.querySelector(".ff-yaml")
    const set = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, "value").set
    set.call(ta, "id: synced\nservices:\n  web:\n    image: docker.io/library/nginx:latest\n")
    ta.dispatchEvent(new Event("input", {bubbles: true}))
  })
  await page.waitForFunction(() =>
    document.querySelector("#stack-id")?.value === "synced"
      && document.querySelector(".ff-service-name")?.value === "web"
      && (document.querySelector(".ff-panel input[list='ff-images']")?.value || "").includes("nginx:latest"),
  {timeout: 5000})
  const nameVal = await page.$eval(".ff-service-name", (el) => el.value)
  const imageVal = await page.$eval(".ff-panel input[list='ff-images']", (el) => el.value)
  assert.equal(nameVal, "web")
  assert.match(imageVal, /nginx:latest/)
})

test("maps working_dir between the form and YAML", async () => {
  if (!page) return
  await goto(page, "/stack/new")
  await page.evaluate(() => {
    const el = document.querySelector('.ff-panel input[placeholder="/workspace"]')
    const set = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, "value").set
    set.call(el, "/workspace")
    el.dispatchEvent(new Event("input", {bubbles: true}))
  })
  await page.waitForFunction(() =>
    (document.querySelector(".ff-yaml")?.value || "").includes("working_dir: /workspace"), {timeout: 5000})
  const yaml1 = await page.$eval(".ff-yaml", (el) => el.value)
  assert.match(yaml1, /working_dir: \/workspace/)

  await page.evaluate(() => {
    const ta = document.querySelector(".ff-yaml")
    const set = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, "value").set
    set.call(ta, "id: wd\nservices:\n  app:\n    image: docker.io/library/alpine:latest\n    working_dir: /data\n")
    ta.dispatchEvent(new Event("input", {bubbles: true}))
  })
  await page.waitForFunction(() =>
    document.querySelector("#stack-id")?.value === "wd"
      && document.querySelector('.ff-panel input[placeholder="/workspace"]')?.value === "/data",
  {timeout: 5000})
  const value = await page.$eval('.ff-panel input[placeholder="/workspace"]', (el) => el.value)
  assert.equal(value, "/data")

  await page.evaluate(() => {
    const el = document.querySelector('.ff-panel input[placeholder="/workspace"]')
    const set = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, "value").set
    set.call(el, "")
    el.dispatchEvent(new Event("input", {bubbles: true}))
  })
  await page.waitForFunction(() =>
    !/working_dir/.test(document.querySelector(".ff-yaml")?.value || ""), {timeout: 5000})
  const yaml2 = await page.$eval(".ff-yaml", (el) => el.value)
  assert.doesNotMatch(yaml2, /working_dir/)
})

test("reports no console errors on the editor", async () => {
  if (!page) return
  page.errors.length = 0 // clear errors from the intentional 400 in the previous test
  await goto(page, "/stack/new")
  assert.deepEqual(page.errors, [])
})
