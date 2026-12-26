/**
 * Shared primitive domain types.
 * Conventions (docs/codegen/01-conventions.md §9): money is integer minor units
 * (paise), dates/timestamps are ISO-8601 strings, ids are opaque strings.
 */

/** Integer minor units of INR (100 paise = ₹1). Never a float. */
export type Paise = number;

/** ISO-8601 date or datetime string, e.g. "2026-12-23" or "2026-12-23T10:44:00Z". */
export type ISODate = string;

export type ID = string;

/** RFC 9457 problem+json — the shape the backend returns on error. */
export interface Problem {
  type: string;
  title: string;
  status: number;
  detail?: string;
  instance?: string;
  code?: string;
  traceId?: string;
}

export interface Paginated<T> {
  items: T[];
  total: number;
  page: number;
  pageSize: number;
}
