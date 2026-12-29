import { Plus, Send } from "lucide-react";
import { useState } from "react";
import { Link, NavLink, useParams } from "react-router";
import { flatten, useApp, useEndpoints, useEndpointStats, type Endpoint } from "@/api/hooks";
import { EmptyState, PageHeader, QueryGate } from "@/components/Page";
import { StatusBadge } from "@/components/StatusBadge";
import { Cell, LoadMore, Row, Table } from "@/components/Table";
import { Button } from "@/components/ui/button";
import { percent } from "@/lib/format";
import { cn } from "@/lib/utils";
import { EventsTab } from "../events/EventsTab";
import { AddEndpointDialog } from "./AddEndpointDialog";
import { SendEventDialog } from "./SendEventDialog";

/** One application: its endpoints (/apps/:app) or its event log (/apps/:app/events). */
export function AppPage({ tab }: { tab: "endpoints" | "events" }) {
  const { app: appUid = "" } = useParams();
  const app = useApp(appUid);
  const [adding, setAdding] = useState(false);
  const [sending, setSending] = useState(false);

  const addButton = (
    <Button variant="outline" onClick={() => setAdding(true)}>
      <Plus /> Add endpoint
    </Button>
  );
  const sendButton = (
    <Button onClick={() => setSending(true)}>
      <Send /> Send test event
    </Button>
  );

  return (
    <QueryGate query={app}>
      {() => (
        <>
          <PageHeader
            crumbs={
              <Link to="/apps" className="hover:underline">
                Applications
              </Link>
            }
            title={app.data!.name}
            subtitle={<span className="font-mono text-xs">{app.data!.uid}</span>}
            actions={
              <>
                {addButton}
                {sendButton}
              </>
            }
          />
          <nav className="mb-4 flex gap-1 border-b border-slate-200">
            {(
              [
                ["Endpoints", `/apps/${appUid}`, true],
                ["Events", `/apps/${appUid}/events`, false],
              ] as const
            ).map(([label, to, end]) => (
              <NavLink
                key={label}
                to={to}
                end={end}
                className={({ isActive }) =>
                  cn(
                    "-mb-px border-b-2 px-3 py-2 text-sm font-medium",
                    isActive
                      ? "border-indigo-600 text-indigo-700"
                      : "border-transparent text-slate-500 hover:text-slate-800",
                  )
                }
              >
                {label}
              </NavLink>
            ))}
          </nav>
          {tab === "endpoints" ? (
            <EndpointsTab appUid={appUid} addButton={addButton} />
          ) : (
            <EventsTab appUid={appUid} sendButton={sendButton} />
          )}
          <AddEndpointDialog appUid={appUid} open={adding} onClose={() => setAdding(false)} />
          <SendEventDialog appUid={appUid} open={sending} onClose={() => setSending(false)} />
        </>
      )}
    </QueryGate>
  );
}

function EndpointsTab({ appUid, addButton }: { appUid: string; addButton: React.ReactNode }) {
  const endpoints = useEndpoints(appUid);
  return (
    <QueryGate query={endpoints}>
      {() => {
        const rows = flatten(endpoints.data?.pages);
        if (rows.length === 0) {
          return (
            <EmptyState
              title="No endpoints yet"
              hint="Add the URL where this customer wants to receive webhooks."
              action={addButton}
            />
          );
        }
        return (
          <>
            <Table head={["URL", "Event types", "Status", "Success, 24 h"]}>
              {rows.map((ep) => (
                <EndpointRow key={ep.id} endpoint={ep} />
              ))}
            </Table>
            <LoadMore query={endpoints} />
          </>
        );
      }}
    </QueryGate>
  );
}

function EndpointRow({ endpoint }: { endpoint: Endpoint }) {
  const stats = useEndpointStats(endpoint.id);
  const totals = stats.data?.totals;
  return (
    <Row>
      <Cell className="max-w-md">
        <Link to={`/endpoints/${endpoint.id}`} className="block truncate font-medium text-indigo-700 hover:underline">
          {endpoint.url}
        </Link>
      </Cell>
      <Cell className="font-mono text-xs text-slate-600">
        {endpoint.eventTypes.length ? endpoint.eventTypes.join(", ") : <span className="text-slate-400">all</span>}
      </Cell>
      <Cell>
        <StatusBadge status={endpoint.status} title={endpoint.disabledReason ?? undefined} />
      </Cell>
      <Cell className="tabular-nums text-slate-700">
        {totals ? (
          <span title={`${totals.succeeded} succeeded, ${totals.failed} failed, ${totals.skipped} skipped`}>
            {percent(totals.successRate)}
          </span>
        ) : (
          "…"
        )}
      </Cell>
    </Row>
  );
}
