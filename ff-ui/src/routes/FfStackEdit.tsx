import {useContext, useEffect, useRef, useState} from "preact/hooks"
import {RoutableProps} from "preact-router"
import {parse, stringify} from "yaml"
import {apiV1BrGet, apiV1StackIdGet, apiV1StackPost, apiV1StackStartPost, FgService, FgStack} from "@ui/rpc"
import {uiRoot, VmIdNew} from "@ui/routes"
import {UiContext, usrError} from "@ui/store"
import {messageOf, unwrap} from "@ui/api"
import FfServiceCard from "@ui/components/FfServiceCard"

const ID_PATTERN = /^[A-Za-z0-9-]+$/
const SERVICE_NAME_PATTERN = /^[A-Za-z0-9-]+$/

/**
 * UI-only service entry: a stable key decoupled from the service name so that
 * renaming a service does not remount its DOM (which would drop input focus).
 * Entries are converted to/from the {@code Map<name, FgService>} wire shape only
 * at boundaries (load, YAML parse, save/render).
 */
type Entry = { key: string, name: string, service: FgService }

let keySeq = 0
const nextKey = () => `svc-${++keySeq}`

const toEntries = (services: Map<string, FgService> | Record<string, FgService> | undefined): Entry[] => {
  const pairs: [string, FgService][] = services instanceof Map
    ? [...services.entries()]
    : Object.entries(services || {}) as [string, FgService][]
  return pairs.map(([name, service]) => ({key: nextKey(), name, service}))
}

const toStack = (id: string, bridge: string, entries: Entry[]): FgStack => ({
  id,
  bridge: bridge || undefined,
  // ronove's TS types use Map, but the wire format is a plain JSON object
  // (JSON.stringify(new Map()) === "{}"), so send an object and cast.
  services: Object.fromEntries(entries.map(e => [e.name, e.service])) as unknown as FgStack["services"],
})

const yamlOf = (id: string, bridge: string, entries: Entry[]): string => {
  const obj: { id?: string, bridge?: string, services?: Record<string, FgService> } = {}
  if (id) obj.id = id
  if (bridge) obj.bridge = bridge
  obj.services = Object.fromEntries(entries.map(e => [e.name, e.service]))
  return stringify(obj)
}

const FfStackEdit = (props: RoutableProps & { stackId?: string }) => {
  const isNew = !props.stackId || props.stackId === VmIdNew
  const id = isNew ? "" : props.stackId!
  const {dispatch} = useContext(UiContext)

  const [stackId, setStackId] = useState(id)
  const [bridge, setBridge] = useState("")
  const [entries, setEntries] = useState<Entry[]>([])
  const [yamlText, setYamlText] = useState("")
  const [yamlError, setYamlError] = useState("")
  const [formError, setFormError] = useState("")
  const [bridges, setBridges] = useState<string[]>([])
  const [processing, setProcessing] = useState(false)

  const ready = useRef(false)

  useEffect(() => {
    apiV1BrGet().then(r => setBridges(r.bridges || [])).catch(e => usrError(messageOf(e), dispatch))
    const refreshYaml = (sid: string, br: string, es: Entry[]) => {
      setYamlText(yamlOf(sid, br, es))
      ready.current = true
    }
    if (isNew) {
      const init: Entry[] = [{
        key: nextKey(), name: "app",
        service: {
          image: "docker.io/library/alpine:latest",
          restart: "unless-stopped",
          command: ["/bin/sh", "-c", "sleep 3600"]
        },
      }]
      setEntries(init)
      refreshYaml("", "", init)
    } else {
      apiV1StackIdGet(id).then(unwrap).then(r => {
        const s = r.stack!
        const es = toEntries(s.services)
        setStackId(s.id || id)
        setBridge(s.bridge || "")
        setEntries(es)
        refreshYaml(s.id || id, s.bridge || "", es)
      }).catch(e => usrError(messageOf(e), dispatch))
    }
  }, [id, isNew])

  // Form changes: recompute YAML from the current entries.
  const renderYaml = (sid: string, br: string, es: Entry[]) => setYamlText(yamlOf(sid, br, es))

  const addService = () => {
    const es = [...entries, {
      key: nextKey(),
      name: `service-${entries.length + 1}`,
      service: {image: "", restart: "unless-stopped"}
    }]
    setEntries(es)
    renderYaml(stackId, bridge, es)
  }

  const renameEntry = (key: string, next: string) => {
    const es = entries.map(e => e.key === key ? {...e, name: next} : e)
    setEntries(es)
    renderYaml(stackId, bridge, es)
  }

  const patchEntry = (key: string, patch: Partial<FgService>) => {
    const es = entries.map(e => {
      if (e.key !== key) {
        return e
      }
      const service: FgService = {...e.service, ...patch}
      for (const k of Object.keys(service)) {
        if (service[k as keyof FgService] === undefined) {
          delete service[k as keyof FgService]
        }
      }
      return {...e, service}
    })
    setEntries(es)
    renderYaml(stackId, bridge, es)
  }

  const removeEntry = (key: string) => {
    const es = entries.filter(e => e.key !== key)
    setEntries(es)
    renderYaml(stackId, bridge, es)
  }

  // YAML -> form: reuse existing entry keys by position so inputs keep focus.
  const onYamlEdit = (text: string) => {
    setYamlText(text)
    setFormError("")
    try {
      const obj = (parse(text) || {}) as { id?: string, bridge?: string, services?: Record<string, FgService> }
      setStackId(obj.id || "")
      setBridge(obj.bridge || "")
      const names = Object.keys(obj.services || {})
      setEntries(names.map((name, i) => ({
        key: entries[i]?.key || nextKey(),
        name,
        service: obj.services?.[name] || {},
      })))
      setYamlError("")
    } catch (e) {
      setYamlError(e instanceof Error ? (e.message || String(e)) : String(e))
    }
  }

  const save = (thenStart: boolean) => {
    if (yamlError) {
      usrError(`Fix the YAML error first: ${yamlError}`, dispatch)
      return
    }
    if (isNew) {
      const wantId = stackId.trim()
      if (!wantId) {
        setFormError("A stack id is required (letters, numbers and dash only).")
        return
      }
      if (!ID_PATTERN.test(wantId)) {
        setFormError(`Invalid stack id [${wantId}]: letters, numbers and dash only.`)
        return
      }
    }
    if (entries.length === 0) {
      setFormError("Add at least one service before saving.")
      return
    }
    const seenNames = new Set<string>()
    for (const e of entries) {
      if (!e.name.trim()) {
        setFormError("Service names cannot be empty.")
        return
      }
      if (!SERVICE_NAME_PATTERN.test(e.name)) {
        setFormError(`Invalid service name [${e.name}]: letters, numbers and dash only.`)
        return
      }
      if (seenNames.has(e.name)) {
        setFormError(`Duplicate service name [${e.name}].`)
        return
      }
      seenNames.add(e.name)
      if (!e.service.image?.trim()) {
        setFormError(`Service [${e.name}] needs an image.`)
        return
      }
    }
    setFormError("")
    setProcessing(true)
    const payload = toStack(stackId.trim(), bridge, entries)
    apiV1StackPost(payload)
      .then(unwrap)
      .then(async r => {
        if (thenStart) {
          await apiV1StackStartPost({stackId: r.stack!.id}).then(unwrap)
        }
      })
      .then(() => window.location.replace(uiRoot))
      .catch(e => usrError(messageOf(e), dispatch))
      .finally(() => setProcessing(false))
  }

  return (
    <section>
      <a href={uiRoot}>← Stacks</a>
      <div class="ff-hero-row">
        <div>
          <h1>{isNew ? "New stack" : `Edit ${id}`}</h1>
        </div>
      </div>

      <div class="ff-hero-actions ff-mb-4">
        <button class="ff-pill ff-pill--accent" disabled={processing} onClick={() => save(true)}>Deploy</button>
        <button class="ff-pill" disabled={processing} onClick={() => save(false)}>Save</button>
      </div>

      {formError && <div class="ff-error">{formError}</div>}
      {yamlError && <div class="ff-error">{yamlError}</div>}

      <div class="ff-grid-2" style="max-width:720px">
        <div class="ff-field">
          <label class="ff-form-label" htmlFor="stack-id">Stack id</label>
          <input
            id="stack-id"
            class="ff-input"
            placeholder="my-stack"
            disabled={!isNew}
            value={stackId}
            onInput={(e) => {
              setStackId(e.currentTarget.value)
              renderYaml(e.currentTarget.value, bridge, entries)
            }}
          />
          <div class="ff-form-text ff-muted">Letters, numbers and dash only. Cannot be changed later.</div>
        </div>
        <div class="ff-field">
          <label class="ff-form-label" htmlFor="stack-bridge">Bridge</label>
          <select
            id="stack-bridge"
            class="ff-input"
            value={bridge}
            onChange={(e) => {
              setBridge(e.currentTarget.value)
              renderYaml(stackId, e.currentTarget.value, entries)
            }}
          >
            <option value="">(none)</option>
            {bridges.map(b => <option key={b} value={b}>{b}</option>)}
          </select>
          <div class="ff-form-text ff-muted">Linux bridge the stack's VMs attach to.</div>
        </div>
      </div>

      <div class="ff-edit">
        <div>
          <h2 class="ff-section-title">Services</h2>
          {entries.map(e => (
            <FfServiceCard
              key={e.key}
              name={e.name}
              service={e.service || {}}
              images={[]}
              canRemove={entries.length > 1}
              onRename={(next) => renameEntry(e.key, next)}
              onChange={(patch) => patchEntry(e.key, patch)}
              onRemove={() => removeEntry(e.key)}
            />
          ))}
          <button class="ff-pill" onClick={addService}>+ Add service</button>
        </div>

        <div>
          <h2 class="ff-section-title">YAML</h2>
          <textarea
            class="ff-yaml"
            spellcheck={false}
            rows={28}
            value={yamlText}
            onInput={(e) => onYamlEdit(e.currentTarget.value)}
          />
        </div>
      </div>
    </section>
  )
}

export default FfStackEdit
