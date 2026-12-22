import {useId} from "preact/hooks"
import {FgService} from "@ui/rpc"
import FfArrayInput from "@ui/components/FfArrayInput"

const RESTART_POLICIES = ["always", "unless-stopped", "on-failure", "no"]

/**
 * Per-service form card. Field edits are reported through {@code onChange} as a
 * patch, so the editor can rebuild its state (and the YAML view) rather than
 * mutating the shared object in place.
 */
const FfServiceCard = (
  {name, service, images, onRename, onChange, onRemove, canRemove}:
  {
    name: string, service: FgService, images: string[],
    onRename: (next: string) => void,
    onChange: (patch: Partial<FgService>) => void,
    onRemove: () => void, canRemove: boolean,
  },
) => {
  const uid = useId()
  const fieldId = (field: string) => `${uid}-${field}`

  return (
    <div class="ff-panel ff-mb-4">
      <div class="ff-row">
        <input
          class="ff-input ff-service-name"
          aria-label="Service name"
          value={name}
          onInput={(e) => onRename(e.currentTarget.value)}
        />
        {canRemove && (
          <button class="ff-btn-danger" onClick={onRemove} aria-label="Remove service">×</button>
        )}
      </div>

      <div class="ff-field">
        <label class="ff-form-label" htmlFor={fieldId("image")}>Image</label>
        <input
          id={fieldId("image")}
          class="ff-input"
          list="ff-images"
          placeholder="docker.io/library/alpine:latest"
          value={service.image || ""}
          onInput={(e) => onChange({image: e.currentTarget.value})}
        />
        <datalist id="ff-images">
          {images.map(img => <option key={img} value={img}/>)}
        </datalist>
        <div class="ff-form-text ff-muted">
          Include an explicit registry host, e.g. docker.io/library/alpine:latest.
        </div>
      </div>

      <div class="ff-field">
        <label class="ff-form-label" htmlFor={fieldId("working-dir")}>Working directory</label>
        <input
          id={fieldId("working-dir")}
          class="ff-input"
          placeholder="/workspace"
          value={service.working_dir || ""}
          onInput={(e) => onChange({working_dir: e.currentTarget.value || undefined})}
        />
        <div class="ff-form-text ff-muted">
          Must exist in the image or volume mount; blank inherits the image working directory.
        </div>
      </div>

      <div class="ff-field">
        <label class="ff-form-label" htmlFor={fieldId("restart")}>Restart policy</label>
        <select
          id={fieldId("restart")}
          class="ff-input"
          value={service.restart || ""}
          onChange={(e) => onChange({restart: e.currentTarget.value || undefined})}
        >
          <option value="">unset (no restart)</option>
          {RESTART_POLICIES.map(p => <option key={p} value={p}>{p}</option>)}
        </select>
      </div>

      <div class="ff-grid-2">
        <div class="ff-field">
          <label class="ff-form-label" htmlFor={fieldId("vcpus")}>vCPUs</label>
          <input
            id={fieldId("vcpus")}
            class="ff-input" type="number" min={1}
            value={service.resources?.vcpus ?? 1}
            onInput={(e) => onChange({
              resources: {vcpus: Number.parseInt(e.currentTarget.value || "1", 10), ramMib: service.resources?.ramMib ?? 512},
            })}
          />
        </div>
        <div class="ff-field">
          <label class="ff-form-label" htmlFor={fieldId("ram")}>RAM (MiB)</label>
          <input
            id={fieldId("ram")}
            class="ff-input" type="number" min={128} step={128}
            value={service.resources?.ramMib ?? 512}
            onInput={(e) => onChange({
              resources: {vcpus: service.resources?.vcpus ?? 1, ramMib: Number.parseInt(e.currentTarget.value || "512", 10)},
            })}
          />
        </div>
      </div>

      <FfArrayInput service={service} name="volumes" displayName="Volumes" placeholder="HOST:GUEST[:ro]"
                    setList={(v) => onChange({volumes: v})}/>
      <FfArrayInput service={service} name="environment" displayName="Environment" placeholder="KEY=VALUE"
                    setList={(v) => onChange({environment: v})}/>
      <FfArrayInput service={service} name="entrypoint" displayName="Entrypoint" placeholder="/bin/sh"
                    setList={(v) => onChange({entrypoint: v})}/>
      <FfArrayInput service={service} name="command" displayName="Command" placeholder="-c"
                    setList={(v) => onChange({command: v})}/>
      <FfArrayInput service={service} name="depends_on" displayName="Depends on" placeholder="service name"
                    setList={(v) => onChange({depends_on: v})}/>
    </div>
  )
}

export default FfServiceCard
