import type { FieldValues, Path, UseFormSetError } from "react-hook-form";
import { ApiError } from "@/api/client";

/**
 * Puts the API's per-field validation errors (problem `errors`, 400) on the matching form fields. Returns the
 * message for anything that isn't a field of this form, to show above the buttons.
 */
export function applyApiErrors<T extends FieldValues>(
  error: unknown,
  fields: readonly Path<T>[],
  setError: UseFormSetError<T>,
): string | undefined {
  if (!(error instanceof ApiError)) return error instanceof Error ? error.message : String(error);
  const unmatched: string[] = [];
  for (const e of error.problem?.errors ?? []) {
    const field = fields.find((f) => f === e.field || e.field.startsWith(`${f}[`) || e.field.startsWith(`${f}.`));
    if (field) setError(field, { message: e.message });
    else unmatched.push(e.message);
  }
  if (error.problem?.errors?.length && unmatched.length === 0) return undefined;
  return unmatched.length ? unmatched.join("; ") : error.message;
}

/** "payment.succeeded, payment.failed" -> ["payment.succeeded", "payment.failed"]. */
export function splitList(value: string): string[] {
  return value
    .split(/[\s,]+/)
    .map((s) => s.trim())
    .filter(Boolean);
}
