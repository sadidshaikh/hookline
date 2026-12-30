import { Pause, Pencil, Play, RotateCcw, Trash2 } from "lucide-react";
import { useState } from "react";
import { Link, useParams, useSearchParams } from "react-router";
import { isStatus } from "@/api/client";
import {
  flatten,
  useEndpoint,
  useEndpointDeliveries,
  useEndpointStats,
  useUpdateEndpoint,
  type DeliveryStatus,
  type Endpoint,
} from "@/api/hooks";
import { Id } from "@/components/CopyButton";
import { DetailList, EmptyState, PageHeader, QueryGate, Section } from "@/components/Page";
import { StatusBadge } from "@/components/StatusBadge";
import { Cell, LoadMore, Row, Table } from "@/components/Table";
import { Time } from "@/components/Time";
import { Button } from "@/components/ui/button";
import { Card } from "@/components/ui/card";
import { percent, shortId } from "@/lib/format";
import { HourlyChart } from "@/components/HourlyChart";
import { StatTiles } from "@/components/StatTiles";
import { useHoursParam, WindowPicker } from "@/pages/OverviewPage";
import { cn } from "@/lib/utils";
import { BulkReplayDialog, DeleteEndpointDialog, EditEndpointDialog } from "./EndpointDialogs";

const DISABLED_REASON: Record<string, string> = {
  manual: "disabled by you",
  gone: "disabled automatically: the receiver answered 410 Gone",
};

export function EndpointPage() {
  const { id = "" } = useParams();
  const endpoint = useEndpoint(id);
  if (isStatus(endpoint.error, 404)) {
    return <EmptyState title="Endpoint not found" hint="It may have been deleted." />;
  }
  return <QueryGate query={endpoint}>{() => <EndpointView endpoint={endpoint.data!} />}</QueryGate>;
}

function EndpointView({ endpoint }: { endpoint: Endpoint }) {
  const [dialog, setDialog] = useState<"edit" | "delete" | "replay" | null>(null);
  const update = useUpdateEndpoint(endpoint.id);
  const active = endpoint.status === "active";
  const close = () => setDialog(null);

  return (
    <>
      <PageHeader
        crumbs={
          <>
            <Link to="/apps" className="hover:underline">
              Applications
            </Link>
            {" / "}
            <Link to={`/apps/${endpoint.appUid}`} className="hover:underline">
              {endpoint.appUid}
            </Link>
          </>
        }
        title={endpoint.url}
        subtitle={
          <span className="flex items-center gap-2">
            <StatusBadge status={endpoint.status} />
            {endpoint.disabledReason && DISABLED_REASON[endpoint.disabledReason]}
          </span>
        }
        actions={
          <>
            <Button variant="outline" onClick={() => setDialog("edit")}>
              <Pencil /> Edit
            </Button>
            <Button
              variant="outline"
              disabled={update.isPending}
              onClick={() => update.mutate({ status: active ? "disabled" : "active" })}
            >
              {active ? <Pause /> : <Play />} {active ? "Disable" : "Enable"}
            </Button>
            <Button variant="outline" onClick={() => setDialog("replay")}>
              <RotateCcw /> Replay dead
            </Button>
            <Button variant="outline" className="text-red-700" onClick={() => setDialog("delete")}>
              <Trash2 /> Delete
            </Button>
          </>
        }
      />
      {update.error && <p className="mb-4 text-sm text-red-700">{update.error.message}</p>}
      <div className="space-y-8">
        <Card className="p-5">
          <DetailList
            items={[
              ["Endpoint id", <Id value={endpoint.id} full />],
              [
                "Event types",
                endpoint.eventTypes.length ? (
                  <span className="font-mono text-xs">{endpoint.eventTypes.join(", ")}</span>
                ) : (
                  "all"
                ),
              ],
              ["Rate limit", `${endpoint.rateLimitPerSec} per second`],
              ["Created", <Time iso={endpoint.createdAt} />],
              ["Updated", <Time iso={endpoint.updatedAt} />],
            ]}
          />
        </Card>
        <Health endpointId={endpoint.id} />
      </div>
      <div className="mt-8">
        <Deliveries endpointId={endpoint.id} />
      </div>
      <EditEndpointDialog endpoint={endpoint} open={dialog === "edit"} onClose={close} />
      <DeleteEndpointDialog endpoint={endpoint} open={dialog === "delete"} onClose={close} />
      <BulkReplayDialog endpoint={endpoint} open={dialog === "replay"} onClose={close} />
    </>
  );
}

/** Hourly health from the rollup (ADR-012); the window (24 h or 7 days) is in the URL. */
function Health({ endpointId }: { endpointId: string }) {
  const [hours, setHours] = useHoursParam();
  const stats = useEndpointStats(endpointId, hours);
  const t = stats.data?.totals;
  return (
    <Section title="Health" actions={<WindowPicker hours={hours} onChange={setHours} />}>
      <QueryGate query={stats}>
        {() => (
          <Card className="space-y-5 p-5">
            <StatTiles
              className="lg:grid-cols-5"
              tiles={[
                { label: "Success rate", value: percent(t!.successRate), hint: "succeeded ÷ (succeeded + failed)" },
                { label: "Succeeded", value: t!.succeeded.toLocaleString() },
                { label: "Failed attempts", value: t!.failed.toLocaleString(), hint: "a call was made and did not succeed", tone: t!.failed ? "warn" : undefined },
                { label: "Skipped", value: t!.skipped.toLocaleString(), hint: "no call made: circuit open or endpoint disabled" },
                { label: "Dead", value: t!.dead.toLocaleString(), hint: "deliveries that gave up", tone: t!.dead ? "bad" : undefined },
              ]}
            />
            <HourlyChart series={stats.data!.series} />
          </Card>
        )}
      </QueryGate>
    </Section>
  );
}

const FILTERS: [string, DeliveryStatus | undefined][] = [
  ["All", undefined],
  ["Succeeded", "succeeded"],
  ["Retrying", "retrying"],
  ["Pending", "pending"],
  ["Dead", "dead"],
];

function Deliveries({ endpointId }: { endpointId: string }) {
  const [params, setParams] = useSearchParams();
  const status = (params.get("status") as DeliveryStatus | null) ?? undefined;
  const deliveries = useEndpointDeliveries(endpointId, status);

  return (
    <Section
      title="Deliveries"
      actions={
        <div className="flex gap-1 rounded-md bg-slate-100 p-0.5">
          {FILTERS.map(([label, value]) => (
            <button
              key={label}
              type="button"
              onClick={() => setParams(value ? { status: value } : {})}
              className={cn(
                "rounded px-2.5 py-1 text-xs font-medium",
                status === value ? "bg-white text-slate-900 shadow-sm" : "text-slate-600 hover:text-slate-900",
              )}
            >
              {label}
            </button>
          ))}
        </div>
      }
    >
      <QueryGate query={deliveries}>
        {() => {
          const rows = flatten(deliveries.data?.pages);
          if (rows.length === 0) {
            return (
              <EmptyState
                title={status ? `No ${status} deliveries` : "No deliveries yet"}
                hint={status ? undefined : "Send a test event from the application page."}
              />
            );
          }
          return (
            <>
              <Table head={["Delivery", "Status", "Tries", "Last answer", "Event", "Created", "Next try"]}>
                {rows.map((d) => (
                  <Row key={d.id}>
                    <Cell>
                      <Link to={`/deliveries/${d.id}`} className="font-mono text-xs font-medium text-indigo-700 hover:underline">
                        {shortId(d.id)}
                      </Link>
                    </Cell>
                    <Cell>
                      <StatusBadge status={d.status} title={d.deadReason ?? undefined} />
                      {d.replayNo > 0 && <span className="ml-1 text-xs text-slate-500">replay {d.replayNo}</span>}
                    </Cell>
                    <Cell className="tabular-nums">{d.attemptCount}</Cell>
                    <Cell className="max-w-56 truncate text-xs text-slate-600" title={d.lastError ?? undefined}>
                      {d.lastStatusCode ?? d.lastError ?? "—"}
                    </Cell>
                    <Cell>
                      <Link to={`/events/${d.eventId}`} className="font-mono text-xs text-indigo-700 hover:underline">
                        {shortId(d.eventId)}
                      </Link>
                    </Cell>
                    <Cell className="text-slate-500">
                      <Time iso={d.createdAt} />
                    </Cell>
                    <Cell className="text-slate-500">
                      <Time iso={d.nextAttemptAt} />
                    </Cell>
                  </Row>
                ))}
              </Table>
              <LoadMore query={deliveries} />
            </>
          );
        }}
      </QueryGate>
    </Section>
  );
}
