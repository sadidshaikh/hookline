const relativeFormat = new Intl.RelativeTimeFormat(undefined, { numeric: "auto" });
const exactFormat = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "medium" });

const UNITS: [Intl.RelativeTimeFormatUnit, number][] = [
  ["day", 86_400],
  ["hour", 3_600],
  ["minute", 60],
  ["second", 1],
];

/** "3 minutes ago", "in 20 seconds". */
export function relative(iso: string, now = Date.now()): string {
  const seconds = Math.round((new Date(iso).getTime() - now) / 1000);
  for (const [unit, size] of UNITS) {
    if (Math.abs(seconds) >= size || unit === "second") {
      return relativeFormat.format(Math.round(seconds / size), unit);
    }
  }
  return iso;
}

export function exact(iso: string): string {
  return exactFormat.format(new Date(iso));
}

/**
 * The last 8 characters, after an ellipsis. Not the first 8: event and endpoint ids are UUIDv7, whose leading
 * characters are a timestamp, so everything created in the same minute would look the same.
 */
export function shortId(id: string): string {
  return `…${id.slice(-8)}`;
}

/** 0.8406 -> "84.1%"; null (nothing attempted) -> "—". */
export function percent(rate: number | null | undefined): string {
  return rate == null ? "—" : `${(rate * 100).toFixed(rate === 1 ? 0 : 1)}%`;
}

/** A Date as the value of an <input type="datetime-local">, in local time. */
export function toLocalInput(date: Date): string {
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}
