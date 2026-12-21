import {after, before, test} from "node:test"
import assert from "node:assert/strict"
import {mkdir, rm, writeFile} from "node:fs/promises"
import path from "node:path"
import {
  apiUrl,
  closeBrowser,
  deleteStack,
  goto,
  openPage,
  requireUi,
  seedStack,
  text,
  waitForText,
} from "./harness.mjs"

const ID = "e2e-corrupt"
const PEER = "e2e-corrupt-peer"
const VM_DIR = process.env.FF_E2E_VM_DIR
let page
let seeded = false

before(async () => {
  if (VM_DIR && await requireUi()) {
    page = await openPage()
    const dir = path.join(VM_DIR, ID)
    await mkdir(dir, {recursive: true})
    await writeFile(path.join(dir, "stack.json"), "{not valid json")
    await seedStack({
      id: PEER,
      services: {
        app: {image: "docker.io/library/alpine:latest", restart: "no"},
      },
    })
    seeded = true
  }
})

after(async () => {
  if (seeded) {
    await deleteStack(PEER)
    await rm(path.join(VM_DIR, ID), {recursive: true, force: true})
  }
  await closeBrowser()
})

test("lists a corrupt stack as failed without hiding valid stacks", async () => {
  if (!page) return
  const res = await fetch(apiUrl("/v1/stack"))
  assert.equal(res.status, 200)
  const body = await res.json()
  const corrupt = body.stacks.find(s => s.id === ID)
  assert.ok(corrupt, "corrupt stack missing from list")
  assert.equal(corrupt.state, "failed")
  assert.match(corrupt.error || "", /Unable to read stack definition/)

  await goto(page, "/")
  await waitForText(page, "body", ID)
  await waitForText(page, "body", PEER)
  const card = await page.evaluate((id) => {
    const a = [...document.querySelectorAll("article.ff-card a")]
      .find((x) => x.href.endsWith("/stack/" + id))
    return a ? a.parentElement.innerText : null
  }, ID)
  assert.ok(card, "corrupt stack card not found")
  assert.match(card, /FAILED/)
  assert.match(card, /Unable to read stack definition/)
})

test("shows the stack error and disables invalid actions on the detail page", async () => {
  if (!page) return
  await goto(page, `/stack/${ID}`)
  await waitForText(page, "body", "Unable to read stack definition")
  const state = await page.evaluate(() => {
    const btn = (label) => [...document.querySelectorAll("button")]
      .find((x) => x.textContent.trim() === label)
    const editLink = [...document.querySelectorAll("a")]
      .find((x) => x.getAttribute("href") === "/stack/" + "e2e-corrupt" + "/edit")
    const editDisabled = [...document.querySelectorAll("[aria-disabled='true']")]
      .find((x) => x.textContent.trim() === "Edit")
    return {
      start: btn("Start")?.disabled,
      stop: btn("Stop")?.disabled,
      update: btn("Update")?.disabled,
      editLink: !!editLink,
      editDisabled: !!editDisabled,
    }
  })
  assert.equal(state.start, true, "Start should be disabled for a corrupt stack")
  assert.equal(state.stop, true, "Stop should be disabled for a corrupt stack")
  assert.equal(state.update, true, "Update should be disabled for a corrupt stack")
  assert.equal(state.editLink, false, "Edit link should not be rendered for a corrupt stack")
  assert.equal(state.editDisabled, true, "Edit should be disabled for a corrupt stack")
  assert.match(await text(page, ".ff-error"), /Unable to read stack definition/)
})
