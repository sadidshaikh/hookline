import { Link, useSearchParams } from "react-router";
import { useTenantStats } from "@/api/hooks";
import { HourlyChart } from "@/components/HourlyChart";
import { EmptyState, PageHeader, QueryGate, Section } from "@/components/Page";
import { StatTiles } from "@/components/StatTiles";
import { Cell, Row, Table } from "@/components/Table";
import { Card } from "@/components/ui/card";
import { percent } from "@/lib/format";
import { cn } from "@/lib/utils";

export const WINDOWS = [
  [24, "24 hours"],
  [168, "7 days"],
] as const;

/** The window picker for stats pages; the choice lives in the URL (?hours=168). */
export function useHoursParam(): [number, (hours: number) => void] {
  const [params, setParams] = useSearchParams();
  const hours = params.get("hours") === "168" ? 168 : 24;
  return [
    hours,
    (h) =>
      setParams((p) => {
        if (h === 24) p.delete("hours");
        else p.set("hours", String(h));
        return p;
      }),
  ];
}

export function WindowPicker({ hours, onChange }: { hours: number; onChange: (h: number) => void }) {
  return (
    <div className="flex gap-1 rounded-md bg-slate-100 p-0.5">
      {WINDOWS.map(([h, label]) => (
        <button
          key={h}
          type="button"
          onClick={() => onChange(h)}
          className={cn(
            "rounded px-2.5 py-1 text-xs font-medium",
            hours === h ? "bg-white text-slate-900 shadow-sm" : "text-slate-600 hover:text-slate-900",
          )}
        >
          {label}
        </button>
      ))}
    </div>
  );
}

/** The tenant's delivery health (docs/08 §2, GET /v1/stats). */
export function OverviewPage() {
  const [hours, setHours] = useHoursParam();
  const stats = useTenantStats(hours);

  return (
    <>
      <PageHeader
        title="Overview"
        subtitle="Delivery attempts to all your endpoints. Counts are a moment behind live traffic."
        actions={<WindowPicker hours={hours} onChange={setHours} />}
      />
      <QueryGate query={stats}>
        {() => {
          const s = stats.data!;
          const t = s.totals;
          const attempts = t.succeeded + t.failed + t.skipped;
          if (attempts === 0 && s.disabledEndpoints === 0) {
            return (
              <EmptyState
                title={`No deliveries in the last ${hours === 24 ? "24 hours" : "7 days"}`}
                hint="Create an application, add an endpoint and send a test event: the overview fills in as it is delivered."
                action={
                  <Link to="/apps" className="text-sm font-medium text-indigo-700 hover:underline">
                    Go to applications →
                  </Link>
                }
              />
            );
          }
          return (
            <div className="space-y-8">
              <StatTiles
                tiles={[
                  { label: "Success rate", value: percent(t.successRate), hint: "succeeded ÷ (succeeded + failed)" },
                  { label: "Succeeded", value: t.succeeded.toLocaleString() },
                  { label: "Failed attempts", value: t.failed.toLocaleString(), hint: "a call was made and did not succeed", tone: t.failed ? "warn" : undefined },
                  { label: "Skipped", value: t.skipped.toLocaleString(), hint: "no call made: circuit open or endpoint disabled" },
                  { label: "Dead deliveries", value: t.dead.toLocaleString(), hint: "gave up; can be replayed", tone: t.dead ? "bad" : undefined },
                  { label: "Disabled endpoints", value: s.disabledEndpoints, hint: "by you, or after a 410 Gone", tone: s.disabledEndpoints ? "warn" : undefined },
                ]}
              />
              <Card className="p-5">
                <h2 className="mb-3 text-sm font-medium text-slate-500">Attempts per hour</h2>
                <HourlyChart series={s.series} height={260} />
              </Card>
              <Section title="Endpoints failing most">
                {s.topFailing.length === 0 ? (
                  <EmptyState title="No failed attempts in this window" />
                ) : (
                  <Table head={["Endpoint", "Failed", "Succeeded", "Success rate"]}>
                    {s.topFailing.map((e) => (
                      <Row key={e.endpointId}>
                        <Cell className="max-w-lg">
                          {e.url ? (
                            <Link to={`/endpoints/${e.endpointId}`} className="block truncate text-indigo-700 hover:underline">
                              {e.url}
                            </Link>
                          ) : (
                            <span className="text-slate-500">deleted endpoint</span>
                          )}
                        </Cell>
                        <Cell className="tabular-nums text-red-700">{e.failed.toLocaleString()}</Cell>
                        <Cell className="tabular-nums">{e.succeeded.toLocaleString()}</Cell>
                        <Cell className="tabular-nums">{percent(e.successRate)}</Cell>
                      </Row>
                    ))}
                  </Table>
                )}
              </Section>
            </div>
          );
        }}
      </QueryGate>
    </>
  );
}
