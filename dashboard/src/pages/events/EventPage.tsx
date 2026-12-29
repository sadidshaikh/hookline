import { Link, useParams } from "react-router";
import { isStatus } from "@/api/client";
import { useEndpoint, useEvent, useEventDeliveries, type Delivery } from "@/api/hooks";
import { Id } from "@/components/CopyButton";
import { JsonView } from "@/components/JsonView";
import { DetailList, EmptyState, PageHeader, QueryGate, Section } from "@/components/Page";
import { StatusBadge } from "@/components/StatusBadge";
import { Cell, Row, Table } from "@/components/Table";
import { Time } from "@/components/Time";
import { Card } from "@/components/ui/card";

export function EventPage() {
  const { id = "" } = useParams();
  const event = useEvent(id);
  if (event.isPending || (event.isFetching && isStatus(event.error, 404))) {
    // Right after sending, history may lag a second or two (the query retries 404 meanwhile).
    return <p className="py-6 text-sm text-slate-500">Waiting for the event to be recorded…</p>;
  }
  if (isStatus(event.error, 404)) return <EmptyState title="Event not found" />;
  return (
    <QueryGate query={event}>
      {() => {
        const ev = event.data!;
        return (
          <>
            <PageHeader
              crumbs={
                <>
                  <Link to="/apps" className="hover:underline">
                    Applications
                  </Link>
                  {" / "}
                  <Link to={`/apps/${ev.appUid}/events`} className="hover:underline">
                    {ev.appUid}
                  </Link>
                </>
              }
              title={<span className="font-mono">{ev.eventType}</span>}
              subtitle={<Id value={ev.id} full />}
            />
            <div className="grid gap-6 lg:grid-cols-[2fr_3fr]">
              <Card className="h-fit p-5">
                <DetailList
                  items={[
                    ["Application", <Link to={`/apps/${ev.appUid}`} className="text-indigo-700 hover:underline">{ev.appUid}</Link>],
                    ["Created", <Time iso={ev.createdAt} />],
                    ["Idempotency key", ev.idempotencyKey ? <span className="font-mono text-xs">{ev.idempotencyKey}</span> : "—"],
                  ]}
                />
              </Card>
              <Section title="Payload">
                <JsonView value={ev.payload} />
              </Section>
            </div>
            <div className="mt-8">
              <EventDeliveries eventId={ev.id} />
            </div>
          </>
        );
      }}
    </QueryGate>
  );
}

function EventDeliveries({ eventId }: { eventId: string }) {
  const deliveries = useEventDeliveries(eventId);
  return (
    <Section title="Deliveries">
      <QueryGate query={deliveries}>
        {() => {
          const rows = deliveries.data!.data;
          if (rows.length === 0) {
            return (
              <EmptyState
                title="No deliveries"
                hint="No active endpoint of this application subscribes to this event type (or the fan-out hasn't been recorded yet)."
              />
            );
          }
          return (
            <Table head={["Endpoint", "Status", "Tries", "Last answer", "Updated", ""]}>
              {rows.map((d) => (
                <DeliveryRow key={d.id} delivery={d} />
              ))}
            </Table>
          );
        }}
      </QueryGate>
    </Section>
  );
}

function DeliveryRow({ delivery: d }: { delivery: Delivery }) {
  const endpoint = useEndpoint(d.endpointId);
  return (
    <Row>
      <Cell className="max-w-sm">
        {endpoint.data ? (
          <Link to={`/endpoints/${d.endpointId}`} className="block truncate text-indigo-700 hover:underline">
            {endpoint.data.url}
          </Link>
        ) : (
          <span className="text-slate-500">
            <Id value={d.endpointId} /> {isStatus(endpoint.error, 404) && "(deleted)"}
          </span>
        )}
      </Cell>
      <Cell>
        <StatusBadge status={d.status} title={d.deadReason ?? undefined} />
      </Cell>
      <Cell className="tabular-nums">{d.attemptCount}</Cell>
      <Cell className="text-xs text-slate-600">{d.lastStatusCode ?? d.lastError ?? "—"}</Cell>
      <Cell className="text-slate-500">
        <Time iso={d.updatedAt} />
      </Cell>
      <Cell>
        <Link to={`/deliveries/${d.id}`} className="text-xs font-medium text-indigo-700 hover:underline">
          Attempts →
        </Link>
      </Cell>
    </Row>
  );
}
