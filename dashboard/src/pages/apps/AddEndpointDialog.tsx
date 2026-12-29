import { zodResolver } from "@hookform/resolvers/zod";
import { useState } from "react";
import { useForm } from "react-hook-form";
import { z } from "zod";
import { useCreateEndpoint } from "@/api/hooks";
import { CopyButton } from "@/components/CopyButton";
import { Button } from "@/components/ui/button";
import { Dialog, DialogActions } from "@/components/ui/dialog";
import { Field } from "@/components/ui/field";
import { Input } from "@/components/ui/input";
import { applyApiErrors, splitList } from "@/lib/forms";

const EVENT_TYPE = /^[a-z0-9_]+(\.[a-z0-9_]+)*$/;

/** Shared with the edit dialog: the API's rules for an endpoint, checked before sending. */
export const endpointSchema = z.object({
  url: z
    .string()
    .trim()
    .refine((v) => /^https?:\/\//.test(v) && URL.canParse(v), "A full URL, e.g. https://shoestore.in/webhooks"),
  eventTypes: z
    .string()
    .refine(
      (v) => splitList(v).every((t) => EVENT_TYPE.test(t)),
      "Event types look like payment.succeeded (lower case, digits, _ and dots)",
    ),
  rateLimitPerSec: z.number({ error: "A number from 1 to 1000" }).int().min(1).max(1000),
});
export type EndpointForm = z.infer<typeof endpointSchema>;
export const ENDPOINT_FIELDS = ["url", "eventTypes", "rateLimitPerSec"] as const;

export function EndpointFields({ form }: { form: ReturnType<typeof useForm<EndpointForm>> }) {
  const { errors } = form.formState;
  return (
    <>
      <Field
        id="ep-url"
        label="URL"
        hint="Where events are POSTed. Must be https and resolve to a public address."
        error={errors.url?.message}
      >
        <Input
          id="ep-url"
          placeholder="https://shoestore.in/webhooks"
          autoFocus
          {...form.register("url")}
          aria-invalid={!!errors.url || undefined}
        />
      </Field>
      <Field
        id="ep-types"
        label="Event types"
        hint="Comma-separated. Leave empty to receive every event type."
        error={errors.eventTypes?.message}
      >
        <Input
          id="ep-types"
          className="font-mono"
          placeholder="payment.succeeded, payment.failed"
          {...form.register("eventTypes")}
          aria-invalid={!!errors.eventTypes || undefined}
        />
      </Field>
      <Field
        id="ep-rate"
        label="Rate limit (deliveries per second)"
        hint="1 to 1000. Hookline never sends faster than this."
        error={errors.rateLimitPerSec?.message}
      >
        <Input
          id="ep-rate"
          type="number"
          min={1}
          max={1000}
          className="w-32"
          {...form.register("rateLimitPerSec", { valueAsNumber: true })}
          aria-invalid={!!errors.rateLimitPerSec || undefined}
        />
      </Field>
    </>
  );
}

/**
 * Creates an endpoint, then shows its signing secret: the only time it is ever shown. The dialog can't be dismissed
 * until the user confirms they stored it.
 */
export function AddEndpointDialog({ appUid, open, onClose }: { appUid: string; open: boolean; onClose: () => void }) {
  const create = useCreateEndpoint(appUid);
  const [formError, setFormError] = useState<string>();
  const [stored, setStored] = useState(false);
  const form = useForm<EndpointForm>({
    resolver: zodResolver(endpointSchema),
    defaultValues: { url: "", eventTypes: "", rateLimitPerSec: 50 },
  });
  const created = create.data;

  function close() {
    form.reset();
    create.reset();
    setFormError(undefined);
    setStored(false);
    onClose();
  }

  const submit = form.handleSubmit((v) => {
    setFormError(undefined);
    create.mutate(
      { url: v.url, eventTypes: splitList(v.eventTypes), rateLimitPerSec: v.rateLimitPerSec },
      { onError: (error) => setFormError(applyApiErrors(error, ENDPOINT_FIELDS, form.setError)) },
    );
  });

  if (created) {
    return (
      <Dialog open={open} onClose={close} dismissable={false} title="Endpoint created">
        <div className="space-y-4 text-sm">
          <p className="text-slate-700">
            This is the endpoint's <strong>signing secret</strong>. Give it to the receiver so it can verify the{" "}
            <code className="font-mono text-xs">webhook-signature</code> header.{" "}
            <strong>It is shown only now</strong>: Hookline can't show it again.
          </p>
          <div className="flex items-center gap-2 rounded-md border border-amber-300 bg-amber-50 p-3">
            <code className="min-w-0 flex-1 break-all font-mono text-xs text-slate-900">{created.secret}</code>
            <CopyButton value={created.secret} label="Copy secret" />
          </div>
          <label className="flex items-center gap-2 text-slate-700">
            <input type="checkbox" checked={stored} onChange={(e) => setStored(e.target.checked)} />
            I've stored the secret
          </label>
        </div>
        <DialogActions>
          <Button disabled={!stored} onClick={close}>
            Done
          </Button>
        </DialogActions>
      </Dialog>
    );
  }

  return (
    <Dialog open={open} onClose={close} title="Add endpoint" description={`For application ${appUid}.`}>
      <form onSubmit={submit} className="space-y-4" noValidate>
        <EndpointFields form={form} />
        {formError && <p className="text-sm text-red-700">{formError}</p>}
        <DialogActions>
          <Button type="button" variant="outline" onClick={close}>
            Cancel
          </Button>
          <Button type="submit" disabled={create.isPending}>
            {create.isPending ? "Adding…" : "Add endpoint"}
          </Button>
        </DialogActions>
      </form>
    </Dialog>
  );
}
