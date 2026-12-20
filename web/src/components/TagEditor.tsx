import { type FormEvent, useId, useRef, useState } from "react";
import type { Asset } from "../contract/assets.js";
import { api } from "../api/instance.js";
import { daysInMonth, samePartialDate } from "../contract/partialDate.js";
import { capturedOnLabel, monthName } from "../lib/format.js";
import {
  dayChoices,
  EMPTY_FIELDS,
  fieldsFromPartialDate,
  futureDateError,
  type PartialDateField,
  type PartialDateFields,
  partialDateFromFields,
} from "../lib/partialDateFields.js";
import { addPeople } from "../lib/people.js";
import { describeError } from "../lib/requestError.js";
import { useAnnounce } from "./Announcer.js";
import { PeopleInput } from "./PeopleInput.js";
import { buttonClass, inputClass, labelClass, primaryButtonClass } from "./ui.js";

const MONTHS = Array.from({ length: 12 }, (_, index) => index + 1);

type TagEditorProps = { asset: Asset; onSaved: (asset: Asset) => void; onCancel: () => void };

/** The date it was taken (year, year and month, or a full date) and who is in it. */
export function TagEditor({ asset, onSaved, onCancel }: TagEditorProps) {
  const announce = useAnnounce();
  const [fields, setFields] = useState<PartialDateFields>(() => fieldsFromPartialDate(asset.capturedOn));
  const [people, setPeople] = useState<string[]>(() => asset.people.map((person) => person.name));
  const [draft, setDraft] = useState("");
  const [dateError, setDateError] = useState<{ field: PartialDateField; message: string } | null>(null);
  // Said out loud when a new year or month has no such day, so the day isn't dropped silently.
  const [dayNote, setDayNote] = useState<string | null>(null);
  const [peopleError, setPeopleError] = useState<string | null>(null);
  const [saveError, setSaveError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const refs = {
    year: useRef<HTMLInputElement>(null),
    month: useRef<HTMLSelectElement>(null),
    day: useRef<HTMLSelectElement>(null),
  };
  const ids = { year: useId(), month: useId(), day: useId(), hint: useId(), error: useId(), note: useId() };
  const fromFile =
    asset.capturedOnSource === "file" &&
    JSON.stringify(fields) === JSON.stringify(fieldsFromPartialDate(asset.capturedOn));

  const change = (next: Partial<PartialDateFields>) => {
    setDateError(null);
    const merged = { ...fields, ...next };
    let note: string | null = null;
    if (merged.month === "") {
      merged.day = "";
    } else if (merged.day !== "" && !dayChoices(merged).includes(Number(merged.day))) {
      const month = Number(merged.month);
      note = `Day ${merged.day} cleared: ${monthName(month)} ${merged.year} has ${daysInMonth(Number(merged.year), month)} days.`;
      merged.day = "";
    }
    setDayNote(note);
    setFields(merged);
  };

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    setSaveError(null);
    const date = partialDateFromFields(fields);
    if (!date.ok) {
      setDateError({ field: date.field, message: date.message });
      refs[date.field].current?.focus();
      return;
    }
    // A date kept as it was may stay in the future: a camera's wrong clock.
    const future =
      date.date && !samePartialDate(asset.capturedOn, date.date) ? futureDateError(date.date, new Date()) : null;
    if (future) {
      setDateError(future);
      refs[future.field].current?.focus();
      return;
    }
    let names = people;
    if (draft.trim() !== "") {
      const added = addPeople(people, draft);
      if (!added.ok) {
        setPeopleError(added.message);
        return;
      }
      names = added.names;
      setPeople(names);
      setDraft("");
    }
    setSaving(true);
    try {
      const updated = await api.setTags(asset.id, { capturedOn: date.date, people: names });
      announce(`Saved tags for ${updated.name}.`);
      onSaved(updated);
    } catch (error) {
      setSaveError(describeError(error));
      setSaving(false);
    }
  };

  const describedBy = (field: PartialDateField) =>
    [ids.hint, field === "day" && dayNote ? ids.note : null, dateError?.field === field ? ids.error : null]
      .filter(Boolean)
      .join(" ");
  return (
    <form onSubmit={submit} noValidate aria-label="Edit tags" className="space-y-5 border-t border-white/10 pt-5">
      <fieldset className="space-y-2">
        <legend className={labelClass}>{capturedOnLabel(asset.kind)}</legend>
        {/* Phones: Year on its own row, then Month and Day side by side, so neither select cuts its text. */}
        <div className="grid grid-cols-2 gap-2 sm:grid-cols-[5rem_minmax(0,1fr)_7rem]">
          <div className="space-y-1">
            <label htmlFor={ids.year} className="text-xs text-white/50">
              Year
            </label>
            <input
              ref={refs.year}
              id={ids.year}
              inputMode="numeric"
              autoComplete="off"
              maxLength={4}
              placeholder="2010"
              value={fields.year}
              onChange={(event) => change({ year: event.target.value.replace(/\D/g, "") })}
              aria-invalid={dateError?.field === "year" ? true : undefined}
              aria-describedby={describedBy("year")}
              className={inputClass}
            />
          </div>
          <div className="col-start-1 space-y-1 sm:col-start-auto">
            <label htmlFor={ids.month} className="text-xs text-white/50">
              Month
            </label>
            <select
              ref={refs.month}
              id={ids.month}
              value={fields.month}
              onChange={(event) => change({ month: event.target.value })}
              aria-invalid={dateError?.field === "month" ? true : undefined}
              aria-describedby={describedBy("month")}
              className={inputClass}
            >
              <option value="">No month</option>
              {MONTHS.map((month) => (
                <option key={month} value={String(month)}>
                  {monthName(month)}
                </option>
              ))}
            </select>
          </div>
          <div className="space-y-1">
            <label htmlFor={ids.day} className="text-xs text-white/50">
              Day
            </label>
            <select
              ref={refs.day}
              id={ids.day}
              value={fields.day}
              disabled={fields.month === ""}
              onChange={(event) => change({ day: event.target.value })}
              aria-invalid={dateError?.field === "day" ? true : undefined}
              aria-describedby={describedBy("day")}
              className={inputClass}
            >
              <option value="">No day</option>
              {dayChoices(fields).map((day) => (
                <option key={day} value={String(day)}>
                  {day}
                </option>
              ))}
            </select>
          </div>
        </div>
        <p id={ids.hint} className="text-xs text-white/55">
          {fromFile ? "Filled in from the file. " : ""}A year alone is fine, or a year and month.
        </p>
        <p id={ids.note} role="status" className="text-xs text-amber-200 empty:hidden">
          {dayNote}
        </p>
        {dateError ? (
          <p id={ids.error} role="alert" className="text-xs text-rose-300">
            {dateError.message}
          </p>
        ) : null}
        <button
          type="button"
          onClick={() => {
            setDateError(null);
            setDayNote(null);
            setFields(EMPTY_FIELDS);
          }}
          className={buttonClass}
        >
          Clear date
        </button>
      </fieldset>
      <PeopleInput
        names={people}
        onChange={setPeople}
        draft={draft}
        onDraftChange={setDraft}
        error={peopleError}
        onError={setPeopleError}
      />
      {saveError ? (
        <p role="alert" className="text-sm text-rose-300">
          {saveError}
        </p>
      ) : null}
      <div className="flex flex-wrap gap-2">
        <button type="submit" disabled={saving} className={primaryButtonClass}>
          {saving ? "Saving…" : "Save tags"}
        </button>
        <button type="button" onClick={onCancel} className={buttonClass}>
          Cancel
        </button>
      </div>
    </form>
  );
}
