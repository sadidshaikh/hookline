import { Plus } from "lucide-react";
import { useState } from "react";
import { Link } from "react-router";
import { flatten, useApps } from "@/api/hooks";
import { EmptyState, PageHeader, QueryGate } from "@/components/Page";
import { Cell, LoadMore, Row, Table } from "@/components/Table";
import { Time } from "@/components/Time";
import { Button } from "@/components/ui/button";
import { CreateAppDialog } from "./CreateAppDialog";

export function AppsPage() {
  const apps = useApps();
  const [creating, setCreating] = useState(false);
  const create = (
    <Button onClick={() => setCreating(true)}>
      <Plus /> Create application
    </Button>
  );

  return (
    <>
      <PageHeader title="Applications" subtitle="Your customers, each with their own webhook endpoints." actions={create} />
      <QueryGate query={apps}>
        {() => {
          const rows = flatten(apps.data?.pages);
          if (rows.length === 0) {
            return (
              <EmptyState
                title="No applications yet"
                hint="Create one for each customer that receives your webhooks."
                action={create}
              />
            );
          }
          return (
            <>
              <Table head={["Name", "uid", "Created"]}>
                {rows.map((app) => (
                  <Row key={app.uid}>
                    <Cell>
                      <Link to={`/apps/${app.uid}`} className="font-medium text-indigo-700 hover:underline">
                        {app.name}
                      </Link>
                    </Cell>
                    <Cell className="font-mono text-xs text-slate-600">{app.uid}</Cell>
                    <Cell className="text-slate-500">
                      <Time iso={app.createdAt} />
                    </Cell>
                  </Row>
                ))}
              </Table>
              <LoadMore query={apps} />
            </>
          );
        }}
      </QueryGate>
      <CreateAppDialog open={creating} onClose={() => setCreating(false)} />
    </>
  );
}
