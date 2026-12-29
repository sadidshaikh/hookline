import { type FormEvent, type ReactNode } from "react";
import { Link, useSearchParams } from "react-router";
import { flatten, useEvents, type EventFilter } from "@/api/hooks";
import { Id } from "@/components/CopyButton";
import { EmptyState, QueryGate } from "@/components/Page";
import { Cell, LoadMore, Row, Table } from "@/components/Table";
import { Time } from "@/components/Time";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { toLocalInput } from "@/lib/format";

/** datetime-local value (local time) <-> ISO instant for the API. */
function toIso(local: string | null): string | undefined {
  if (!local) return undefined;
  const d = new Date(local);
  return Number.isNaN(d.getTime()) ? undefined : d.toISOString();
}

/** The event log of an app. Filters live in the URL, so a filtered view can be shared as a link. */
export function EventsTab({ appUid, sendButton }: { appUid: string; sendButton: ReactNode }) {
  const [params, setParams] = useSearchParams();
  const filter: EventFilter = {
    eventType: params.get("type") || undefined,
    after: toIso(params.get("after")),
    before: toIso(params.get("before")),
  };
  const filtered = !!(filter.eventType || filter.after || filter.before);
  const events = useEvents(appUid, filter);

  function apply(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    const data = new FormData(e.currentTarget);
    const next = new URLSearchParams();
    for (const key of ["type", "after", "before"]) {
      const v = String(data.get(key) ?? "").trim();
      if (v) next.set(key, v);
    }
    setParams(next);
  }

  return (
    <div className="space-y-4">
      <form onSubmit={apply} className="flex flex-wrap items-end gap-3" key={params.toString()}>
        <label className="space-y-1 text-xs text-slate-500">
          <span>Event type</span>
          <Input name="type" className="w-56 font-mono" placeholder="payment.succeeded" defaultValue={params.get("type") ?? ""} />
        </label>
        <label className="space-y-1 text-xs text-slate-500">
          <span>From</span>
          <Input name="after" type="datetime-local" defaultValue={params.get("after") ?? ""} max={toLocalInput(new Date())} />
        </label>
        <label className="space-y-1 text-xs text-slate-500">
          <span>Until</span>
          <Input name="before" type="datetime-local" defaultValue={params.get("before") ?? ""} />
        </label>
        <Button type="submit" variant="outline">
          Filter
        </Button>
        {filtered && (
          <Button type="button" variant="ghost" onClick={() => setParams(new URLSearchParams())}>
            Clear
          </Button>
        )}
      </form>
      <QueryGate query={events}>
        {() => {
          const rows = flatten(events.data?.pages);
          if (rows.length === 0) {
            return filtered ? (
              <EmptyState title="No events match these filters" />
            ) : (
              <EmptyState title="No events yet" hint="Send a test event to see it delivered." action={sendButton} />
            );
          }
          return (
            <>
              <Table head={["Event type", "Event id", "Idempotency key", "Created"]}>
                {rows.map((ev) => (
                  <Row key={ev.id}>
                    <Cell>
                      <Link to={`/events/${ev.id}`} className="font-mono text-xs font-medium text-indigo-700 hover:underline">
                        {ev.eventType}
                      </Link>
                    </Cell>
                    <Cell>
                      <Id value={ev.id} />
                    </Cell>
                    <Cell className="font-mono text-xs text-slate-500">{ev.idempotencyKey ?? "—"}</Cell>
                    <Cell className="text-slate-500">
                      <Time iso={ev.createdAt} />
                    </Cell>
                  </Row>
                ))}
              </Table>
              <LoadMore query={events} />
            </>
          );
        }}
      </QueryGate>
    </div>
  );
}
