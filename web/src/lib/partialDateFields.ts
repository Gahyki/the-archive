import { daysInMonth, isInTheFuture, MAX_YEAR, MIN_YEAR, PartialDate } from "../contract/partialDate.js";
import { monthName } from "./format.js";

/** The three inputs of the date editor, as typed. month and day are "" or a number as text. */
export type PartialDateFields = { year: string; month: string; day: string };

export type PartialDateField = keyof PartialDateFields;

export type FieldsResult =
  | { ok: true; date: PartialDate | null }
  | { ok: false; field: PartialDateField; message: string };

export const EMPTY_FIELDS: PartialDateFields = { year: "", month: "", day: "" };

export function fieldsFromPartialDate(date: PartialDate | null): PartialDateFields {
  if (!date) {
    return EMPTY_FIELDS;
  }
  return {
    year: String(date.year),
    month: date.month === undefined ? "" : String(date.month),
    day: date.day === undefined ? "" : String(date.day),
  };
}

/** All empty means "no date". Otherwise a year, then optionally a month, then optionally a day. */
export function partialDateFromFields(fields: PartialDateFields): FieldsResult {
  const yearText = fields.year.trim();
  const monthText = fields.month.trim();
  const dayText = fields.day.trim();
  if (yearText === "" && monthText === "" && dayText === "") {
    return { ok: true, date: null };
  }
  if (yearText === "") {
    return { ok: false, field: "year", message: "Enter a year." };
  }
  if (!/^\d{4}$/.test(yearText) || Number(yearText) < MIN_YEAR || Number(yearText) > MAX_YEAR) {
    return { ok: false, field: "year", message: `Enter a year from ${MIN_YEAR} to ${MAX_YEAR}, like 2010.` };
  }
  const year = Number(yearText);
  if (monthText === "") {
    return dayText === ""
      ? { ok: true, date: { year } }
      : { ok: false, field: "month", message: "Choose a month for that day." };
  }
  const month = Number(monthText);
  if (!Number.isInteger(month) || month < 1 || month > 12) {
    return { ok: false, field: "month", message: "Choose a month." };
  }
  if (dayText === "") {
    return { ok: true, date: { year, month } };
  }
  const day = Number(dayText);
  const lastDay = daysInMonth(year, month);
  if (!Number.isInteger(day) || day < 1 || day > lastDay) {
    return { ok: false, field: "day", message: `${monthName(month)} ${year} has ${lastDay} days.` };
  }
  const parsed = PartialDate.safeParse({ year, month, day });
  return parsed.success
    ? { ok: true, date: parsed.data }
    : { ok: false, field: "day", message: parsed.error.issues[0]?.message ?? "Check the date." };
}

/** The api's rule, so the form says it first: the field that puts the date after tomorrow, or null. */
export function futureDateError(date: PartialDate, now: Date): { field: PartialDateField; message: string } | null {
  if (!isInTheFuture(date, now)) {
    return null;
  }
  const field: PartialDateField = isInTheFuture({ year: date.year }, now)
    ? "year"
    : date.month !== undefined && date.day !== undefined && !isInTheFuture({ year: date.year, month: date.month }, now)
      ? "day"
      : "month";
  return { field, message: "That date hasn't happened yet." };
}

/** The days the day picker offers for the chosen year and month (31 until both are known). */
export function dayChoices(fields: PartialDateFields): number[] {
  const year = Number(fields.year);
  const month = Number(fields.month);
  const known = /^\d{4}$/.test(fields.year.trim()) && Number.isInteger(month) && month >= 1 && month <= 12;
  const count = known ? daysInMonth(year, month) : 31;
  return Array.from({ length: count }, (_, index) => index + 1);
}
