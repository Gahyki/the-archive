const focusRing = "focus:outline-hidden focus-visible:ring-1 focus-visible:ring-white/70";

export const buttonClass = `inline-flex min-h-10 items-center justify-center gap-2 rounded-full border border-white/15 px-4 text-[11px] uppercase tracking-[0.2em] text-white/80 transition hover:border-white/40 hover:text-white disabled:pointer-events-none disabled:opacity-40 ${focusRing}`;

export const primaryButtonClass = `inline-flex min-h-10 items-center justify-center gap-2 rounded-full border border-white bg-white px-4 text-[11px] uppercase tracking-[0.2em] text-black transition hover:bg-white/85 disabled:pointer-events-none disabled:opacity-40 ${focusRing}`;

export const dangerButtonClass = `inline-flex min-h-10 items-center justify-center gap-2 rounded-full border border-rose-400/50 px-4 text-[11px] uppercase tracking-[0.2em] text-rose-200 transition hover:border-rose-300 hover:text-rose-100 disabled:pointer-events-none disabled:opacity-40 ${focusRing}`;

/** A small text button for the header: on phones it shares the title's line. */
export const quietButtonClass = `inline-flex min-h-6 items-center text-[11px] uppercase tracking-[0.2em] text-white/70 transition hover:text-white disabled:pointer-events-none disabled:opacity-40 ${focusRing}`;

export const iconButtonClass = `inline-flex size-10 shrink-0 items-center justify-center rounded-full text-white/60 transition hover:text-white disabled:pointer-events-none disabled:opacity-40 ${focusRing}`;

export const linkClass = `underline decoration-white/30 underline-offset-4 hover:decoration-white ${focusRing}`;

export const inputClass =
  "min-h-10 w-full rounded-md border border-white/15 bg-black px-3 text-sm text-white placeholder:text-white/50 focus:border-white/60 focus:outline-hidden aria-invalid:border-rose-400/70";

export const labelClass = "text-[11px] uppercase tracking-[0.2em] text-white/50";

export const sectionHeadingClass = "text-[11px] uppercase tracking-[0.3em] text-white/55";

export const focusRingClass = focusRing;
