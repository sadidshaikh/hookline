import { RotateCcw } from "lucide-react";
import { Link, useParams } from "react-router";
import { isStatus } from "@/api/client";
import { inFlight, useAttempts, useDelivery, useEndpoint, useReplayDelivery, type Attempt } from "@/api/hooks";
import { Id } from "@/components/CopyButton";
import { DetailList, EmptyState, PageHeader, QueryGate, Section } from "@/components/Page";
import { OutcomeBadge, StatusBadge } from "@/components/StatusBadge";
import { Time } from "@/components/Time";
import { Button } from "@/components/ui/button";
import { Card } from "@/components/ui/card";
import { shortId } from "@/lib/format";

const DEAD_REASON: Record<string, string> = {
  exhausted: "every retry failed",
  gone: "the receiver answered 410 Gone",
  endpoint_disabled: "the endpoint was disabled",
  endpoint_deleted: "the endpoint was deleted",
  ssrf_blocked: "the URL resolved to a private address",
};

export function DeliveryPage() {
  const { id = "" } = useParams();
  const delivery = useDelivery(id);
  if (isStatus(delivery.error, 404)) return <EmptyState title="Delivery not found" />;
  return (
    <QueryGate query={delivery}>
      {() => {
        const d = delivery.data!;
        return <DeliveryView delivery={d} />;
      }}
    </QueryGate>
  );
}

function DeliveryView({ delivery: d }: { delivery: NonNullable<ReturnType<typeof useDelivery>["data"]> }) {
  const live = inFlight(d);
  const endpoint = useEndpoint(d.endpointId);
  const attempts = useAttempts(d.id, live);
  const replay = useReplayDelivery(d.id);

  return (
    <>
      <PageHeader
        crumbs={
          <Link to={`/events/${d.eventId}`} className="hover:underline">
            Event {shortId(d.eventId)}
          </Link>
        }
        title="Delivery"
        subtitle={<Id value={d.id} full />}
        actions={
          <Button
            disabled={live || replay.isPending}
            title={live ? "Only succeeded or dead deliveries can be replayed" : undefined}
            onClick={() => replay.mutate()}
          >
            <RotateCcw /> {replay.isPending ? "Replaying…" : "Replay"}
          </Button>
        }
      />
      {replay.isSuccess && (
        <p className="mb-4 rounded-md bg-emerald-50 p-3 text-sm text-emerald-800">
          Replay {replay.data.replayNo} queued. It starts with a fresh retry budget; the receiver sees the same webhook-id.
        </p>
      )}
      {replay.error && (
        <p className="mb-4 text-sm text-red-700">
          {isStatus(replay.error, 409) ? "It is still pending or retrying; replay once it has finished." : replay.error.message}
        </p>
      )}
      <div className="grid gap-6 lg:grid-cols-[2fr_3fr]">
        <Card className="h-fit p-5">
          <DetailList
            items={[
              [
                "Status",
                <span className="flex items-center gap-2">
                  <StatusBadge status={d.status} />
                  {d.deadReason && <span className="text-slate-600">{DEAD_REASON[d.deadReason] ?? d.deadReason}</span>}
                </span>,
              ],
              [
                "Endpoint",
                endpoint.data ? (
                  <Link to={`/endpoints/${d.endpointId}`} className="break-all text-indigo-700 hover:underline">
                    {endpoint.data.url}
                  </Link>
                ) : (
                  <Id value={d.endpointId} />
                ),
              ],
              ["Event", <Link to={`/events/${d.eventId}`} className="font-mono text-xs text-indigo-700 hover:underline">{d.eventId}</Link>],
              ["Tries", `${d.attemptCount}${d.replayNo > 0 ? ` (replay ${d.replayNo})` : ""}`],
              ["Next try", live ? <Time iso={d.nextAttemptAt} /> : "—"],
              ["Created", <Time iso={d.createdAt} />],
              ["Updated", <Time iso={d.updatedAt} />],
            ]}
          />
        </Card>
        <Section title="Attempts">
          <QueryGate query={attempts}>
            {() =>
              attempts.data!.data.length === 0 ? (
                <EmptyState title="Not tried yet" hint={live ? "The first attempt is on its way." : undefined} />
              ) : (
                <Timeline attempts={attempts.data!.data} />
              )
            }
          </QueryGate>
        </Section>
      </div>
    </>
  );
}

/** Every attempt, oldest first, grouped by replay cycle. */
function Timeline({ attempts }: { attempts: Attempt[] }) {
  return (
    <ol className="relative space-y-4 border-l border-slate-200 pl-6">
      {attempts.map((a, i) => (
        <li key={a.id} className="relative">
          <span
            className={`absolute -left-[1.84rem] top-1.5 size-3 rounded-full ring-4 ring-slate-50 ${
              a.outcome === "SUCCEEDED" ? "bg-emerald-500" : a.outcome.startsWith("SKIPPED") ? "bg-slate-400" : "bg-red-500"
            }`}
          />
          {a.replayNo > 0 && (i === 0 || attempts[i - 1]!.replayNo !== a.replayNo) && (
            <div className="mb-2 text-xs font-medium uppercase tracking-wide text-indigo-700">Replay {a.replayNo}</div>
          )}
          <Card className="p-4">
            <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-sm">
              <span className="font-medium text-slate-900">Attempt {a.attemptNo}</span>
              <OutcomeBadge outcome={a.outcome} />
              {a.statusCode != null && <span className="font-mono text-xs text-slate-700">HTTP {a.statusCode}</span>}
              {a.latencyMs != null && <span className="text-xs text-slate-500">{a.latencyMs} ms</span>}
              <span className="ml-auto text-xs text-slate-500">
                <Time iso={a.startedAt} />
              </span>
            </div>
            {a.error && <p className="mt-2 text-xs text-red-700">{a.error}</p>}
            {a.responseSnippet && (
              <pre className="mt-2 max-h-32 overflow-auto rounded bg-slate-50 p-2 font-mono text-xs text-slate-700">
                {a.responseSnippet}
              </pre>
            )}
          </Card>
        </li>
      ))}
    </ol>
  );
}
