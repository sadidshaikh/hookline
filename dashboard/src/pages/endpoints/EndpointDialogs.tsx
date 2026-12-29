import { zodResolver } from "@hookform/resolvers/zod";
import { useState } from "react";
import { useForm } from "react-hook-form";
import { useNavigate } from "react-router";
import { useDeleteEndpoint, useReplayEndpoint, useUpdateEndpoint, type Endpoint } from "@/api/hooks";
import { Button } from "@/components/ui/button";
import { Dialog, DialogActions } from "@/components/ui/dialog";
import { Field } from "@/components/ui/field";
import { Input } from "@/components/ui/input";
import { toLocalInput } from "@/lib/format";
import { applyApiErrors, splitList } from "@/lib/forms";
import { ENDPOINT_FIELDS, EndpointFields, endpointSchema, type EndpointForm } from "../apps/AddEndpointDialog";

/** Changes URL, event types and rate limit. Only changed fields are sent (PATCH). */
export function EditEndpointDialog({ endpoint, open, onClose }: { endpoint: Endpoint; open: boolean; onClose: () => void }) {
  const update = useUpdateEndpoint(endpoint.id);
  const [formError, setFormError] = useState<string>();
  const initial: EndpointForm = {
    url: endpoint.url,
    eventTypes: endpoint.eventTypes.join(", "),
    rateLimitPerSec: endpoint.rateLimitPerSec,
  };
  const form = useForm<EndpointForm>({ resolver: zodResolver(endpointSchema), values: initial });

  function close() {
    form.reset(initial);
    update.reset();
    setFormError(undefined);
    onClose();
  }

  const submit = form.handleSubmit((v) => {
    const changes: Parameters<typeof update.mutate>[0] = {};
    if (v.url !== endpoint.url) changes.url = v.url;
    const types = splitList(v.eventTypes);
    if (types.join(",") !== endpoint.eventTypes.join(",")) changes.eventTypes = types;
    if (v.rateLimitPerSec !== endpoint.rateLimitPerSec) changes.rateLimitPerSec = v.rateLimitPerSec;
    if (Object.keys(changes).length === 0) return close();
    setFormError(undefined);
    update.mutate(changes, {
      onSuccess: close,
      onError: (error) => setFormError(applyApiErrors(error, ENDPOINT_FIELDS, form.setError)),
    });
  });

  return (
    <Dialog open={open} onClose={close} title="Edit endpoint" description="The worker picks up changes within 30 s.">
      <form onSubmit={submit} className="space-y-4" noValidate>
        <EndpointFields form={form} />
        {formError && <p className="text-sm text-red-700">{formError}</p>}
        <DialogActions>
          <Button type="button" variant="outline" onClick={close}>
            Cancel
          </Button>
          <Button type="submit" disabled={update.isPending}>
            {update.isPending ? "Saving…" : "Save"}
          </Button>
        </DialogActions>
      </form>
    </Dialog>
  );
}

/** Deleting is permanent: the user types the endpoint's URL to confirm. */
export function DeleteEndpointDialog({ endpoint, open, onClose }: { endpoint: Endpoint; open: boolean; onClose: () => void }) {
  const del = useDeleteEndpoint(endpoint.id);
  const navigate = useNavigate();
  const [typed, setTyped] = useState("");

  function close() {
    setTyped("");
    del.reset();
    onClose();
  }

  return (
    <Dialog
      open={open}
      onClose={close}
      title="Delete endpoint"
      description="Deliveries still due to it are dropped and become dead. Its history stays. This can't be undone."
    >
      <form
        className="space-y-4"
        onSubmit={(e) => {
          e.preventDefault();
          del.mutate(undefined, {
            onSuccess: () => {
              close();
              navigate(`/apps/${endpoint.appUid}`, { replace: true });
            },
          });
        }}
      >
        <Field id="del-confirm" label="Type the endpoint's URL to confirm">
          <p className="break-all rounded bg-slate-100 px-2 py-1 font-mono text-xs text-slate-700">{endpoint.url}</p>
          <Input id="del-confirm" autoFocus autoComplete="off" value={typed} onChange={(e) => setTyped(e.target.value)} />
        </Field>
        {del.error && <p className="text-sm text-red-700">{del.error.message}</p>}
        <DialogActions>
          <Button type="button" variant="outline" onClick={close}>
            Cancel
          </Button>
          <Button type="submit" variant="destructive" disabled={typed.trim() !== endpoint.url || del.isPending}>
            {del.isPending ? "Deleting…" : "Delete endpoint"}
          </Button>
        </DialogActions>
      </form>
    </Dialog>
  );
}

/** Sends every dead delivery since a time again, each with a fresh retry budget (POST /v1/endpoints/{id}/replay). */
export function BulkReplayDialog({ endpoint, open, onClose }: { endpoint: Endpoint; open: boolean; onClose: () => void }) {
  const replay = useReplayEndpoint(endpoint.id);
  const [since, setSince] = useState(() => toLocalInput(new Date(Date.now() - 24 * 3_600_000)));

  function close() {
    replay.reset();
    onClose();
  }

  return (
    <Dialog
      open={open}
      onClose={close}
      title="Replay dead deliveries"
      description="Every delivery to this endpoint that is dead and whose event was created since this time is sent again, with a fresh retry budget. Receivers see the same webhook-id."
    >
      {replay.isSuccess ? (
        <>
          <p className="text-sm text-slate-700">
            {replay.data === 0 ? "There were no dead deliveries since then." : `${replay.data} deliveries queued for delivery.`}
          </p>
          <DialogActions>
            <Button onClick={close}>Done</Button>
          </DialogActions>
        </>
      ) : (
        <form
          className="space-y-4"
          onSubmit={(e) => {
            e.preventDefault();
            replay.mutate(new Date(since).toISOString());
          }}
        >
          <Field id="replay-since" label="Events created since (your local time)">
            <Input
              id="replay-since"
              type="datetime-local"
              required
              value={since}
              max={toLocalInput(new Date())}
              onChange={(e) => setSince(e.target.value)}
              className="w-60"
            />
          </Field>
          {endpoint.status === "disabled" && (
            <p className="text-sm text-amber-800">This endpoint is disabled: replayed deliveries will be skipped until it is enabled.</p>
          )}
          {replay.error && <p className="text-sm text-red-700">{replay.error.message}</p>}
          <DialogActions>
            <Button type="button" variant="outline" onClick={close}>
              Cancel
            </Button>
            <Button type="submit" disabled={replay.isPending || !since}>
              {replay.isPending ? "Replaying…" : "Replay dead deliveries"}
            </Button>
          </DialogActions>
        </form>
      )}
    </Dialog>
  );
}
