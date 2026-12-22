import {useRef} from "preact/hooks"
import {arrayOf} from "@ui/util"
import {FgService} from "@ui/rpc"

let keySeq = 0

/**
 * Repeatable string-list editor. Reports changes to the parent via {@code setList}
 * so the editor can rebuild state (and the YAML view).
 */
const FfArrayInput = (
  {service, name, displayName, placeholder, setList}:
  {
    service: FgService, name: keyof FgService, displayName: string,
    placeholder?: string, setList: (next: string[]) => void,
  },
) => {
  const list = arrayOf(service, name)
  const keys = useRef<number[]>([])
  while (keys.current.length < list.length) {
    keys.current.push(++keySeq)
  }
  if (keys.current.length > list.length) {
    keys.current.length = list.length
  }

  const update = (next: string[]) => setList(next)

  return (
    <div class="ff-field">
      <div class="ff-form-label">{displayName}</div>
      {list.length > 0 && (
        <ul class="ff-list">
          {list.map((value, index) => (
            <li key={keys.current[index]} class="ff-list-item">
              <input
                class="ff-input"
                aria-label={`${displayName} ${index + 1}`}
                placeholder={placeholder}
                value={value}
                onInput={(e) => {
                  const next = [...list]
                  next[index] = e.currentTarget.value
                  update(next)
                }}
              />
              <button
                class="ff-btn-danger"
                onClick={() => update(list.filter((_, i) => i !== index))}
                aria-label="Remove"
              >
                ×
              </button>
            </li>
          ))}
        </ul>
      )}
      <button class="ff-pill ff-mt8" onClick={() => update([...list, ""])}>
        + Add {displayName}
      </button>
    </div>
  )
}

export default FfArrayInput
