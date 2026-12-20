import { type KeyboardEvent, useEffect, useId, useRef, useState } from "react";
import type { Person } from "../contract/people.js";
import { personKey } from "../contract/people.js";
import { api } from "../api/instance.js";
import { addPeople, freshSuggestions, removePerson } from "../lib/people.js";
import { focusRingClass, inputClass, labelClass } from "./ui.js";

const SUGGESTION_LIMIT = 8;
const SUGGESTION_DELAY_MS = 150;

type PeopleInputProps = {
  names: readonly string[];
  onChange: (names: string[]) => void;
  /** What's typed but not added yet; the form adds it on save. */
  draft: string;
  onDraftChange: (text: string) => void;
  error: string | null;
  onError: (message: string | null) => void;
};

/** Names as removable chips, plus a combobox that suggests people already tagged elsewhere; the suggestions push what follows down, never cover it. */
export function PeopleInput({ names, onChange, draft, onDraftChange, error, onError }: PeopleInputProps) {
  const inputId = useId();
  const listId = useId();
  const hintId = useId();
  const errorId = useId();
  const [suggestions, setSuggestions] = useState<Person[]>([]);
  const [active, setActive] = useState(-1);
  const [open, setOpen] = useState(false);
  const input = useRef<HTMLInputElement>(null);
  const pressing = useRef(false);

  useEffect(() => {
    const q = draft.trim();
    if (q === "") {
      setSuggestions([]);
      return;
    }
    const controller = new AbortController();
    const timer = setTimeout(() => {
      api.listPeople({ q, limit: SUGGESTION_LIMIT }, controller.signal).then(
        (result) => {
          setSuggestions(result.people);
          setActive(-1);
        },
        () => setSuggestions([]),
      );
    }, SUGGESTION_DELAY_MS);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [draft]);

  // A press elsewhere closes the list once its click is done, so what was pressed doesn't move out from under it.
  useEffect(() => {
    if (!open) {
      return;
    }
    const pressed = () => {
      pressing.current = true;
    };
    const done = () => {
      if (pressing.current) {
        pressing.current = false;
        if (document.activeElement !== input.current) {
          setOpen(false);
        }
      }
    };
    window.addEventListener("pointerdown", pressed, true);
    window.addEventListener("click", done);
    window.addEventListener("pointercancel", done);
    return () => {
      window.removeEventListener("pointerdown", pressed, true);
      window.removeEventListener("click", done);
      window.removeEventListener("pointercancel", done);
      pressing.current = false;
    };
  }, [open]);

  const options = freshSuggestions(suggestions, names);
  const expanded = open && draft.trim() !== "" && options.length > 0;
  const activeOption = expanded && active >= 0 ? options[active] : undefined;

  // The option the keys reach stays in sight when the list scrolls.
  useEffect(() => {
    if (expanded && active >= 0) {
      document.getElementById(`${listId}-${active}`)?.scrollIntoView({ block: "nearest" });
    }
  }, [expanded, active, listId]);

  const add = (text: string) => {
    const result = addPeople(names, text);
    if (!result.ok) {
      onError(result.message);
      return;
    }
    onError(null);
    onChange(result.names);
    onDraftChange("");
    setSuggestions([]);
    setActive(-1);
  };

  const onKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      if (options.length === 0) {
        return;
      }
      event.preventDefault();
      setOpen(true);
      const step = event.key === "ArrowDown" ? 1 : -1;
      setActive((index) =>
        index < 0 ? (step > 0 ? 0 : options.length - 1) : (index + step + options.length) % options.length,
      );
    } else if (event.key === "Enter") {
      if (activeOption) {
        event.preventDefault();
        add(activeOption.name);
      } else if (draft.trim() !== "") {
        event.preventDefault();
        add(draft);
      }
    } else if (event.key === "," || event.key === ";") {
      event.preventDefault();
      if (draft.trim() !== "") {
        add(draft);
      }
    } else if (event.key === "Escape" && expanded) {
      event.preventDefault();
      event.stopPropagation();
      setOpen(false);
    }
  };

  return (
    <div className="space-y-2">
      <label htmlFor={inputId} className={labelClass}>
        People
      </label>
      {names.length > 0 ? (
        <ul aria-label="People tagged" className="flex flex-wrap gap-2">
          {names.map((name) => (
            <li
              key={personKey(name)}
              className="inline-flex items-center gap-1 rounded-full border border-white/15 py-0.5 pr-0.5 pl-3 text-sm text-white/85"
            >
              {name}
              <button
                type="button"
                aria-label={`Remove ${name}`}
                onClick={() => onChange(removePerson(names, name))}
                className={`inline-flex size-7 items-center justify-center rounded-full text-white/50 hover:text-white ${focusRingClass}`}
              >
                <span aria-hidden="true">×</span>
              </button>
            </li>
          ))}
        </ul>
      ) : null}
      <div>
        <input
          ref={input}
          id={inputId}
          type="text"
          role="combobox"
          aria-autocomplete="list"
          aria-expanded={expanded}
          aria-controls={listId}
          aria-activedescendant={activeOption ? `${listId}-${active}` : undefined}
          aria-describedby={error ? `${hintId} ${errorId}` : hintId}
          aria-invalid={error ? true : undefined}
          autoComplete="off"
          placeholder="Add a name"
          value={draft}
          onChange={(event) => {
            onDraftChange(event.target.value);
            onError(null);
            setOpen(true);
          }}
          onKeyDown={onKeyDown}
          onFocus={() => setOpen(true)}
          onBlur={() => {
            if (!pressing.current) {
              setOpen(false);
            }
          }}
          className={inputClass}
        />
        <div
          id={listId}
          role="listbox"
          aria-label="Suggested people"
          // Not a Tab stop of its own: Chromium makes a scrolling box one, and Tab there would close the list.
          tabIndex={-1}
          hidden={!expanded}
          className="mt-1 max-h-60 overflow-auto rounded-md border border-white/15 bg-neutral-950 py-1"
        >
          {options.map((person, index) => (
            // biome-ignore lint/a11y/useKeyWithClickEvents: the combobox input handles the keys (aria-activedescendant).
            <div
              key={person.id}
              id={`${listId}-${index}`}
              role="option"
              tabIndex={-1}
              aria-selected={index === active}
              onMouseDown={(event) => event.preventDefault()}
              onClick={() => add(person.name)}
              className={`cursor-pointer px-3 py-2 text-sm ${index === active ? "bg-white/15 text-white" : "text-white/75 hover:bg-white/10"}`}
            >
              {person.name}
            </div>
          ))}
        </div>
      </div>
      <p id={hintId} className="text-xs text-white/55">
        Press Enter or a comma to add a name.
      </p>
      {error ? (
        <p id={errorId} role="alert" className="text-xs text-rose-300">
          {error}
        </p>
      ) : null}
    </div>
  );
}
