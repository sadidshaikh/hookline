import { zodResolver } from "@hookform/resolvers/zod";
import { useState } from "react";
import { useForm } from "react-hook-form";
import { useNavigate } from "react-router";
import { z } from "zod";
import { isStatus } from "@/api/client";
import { useSendEvent } from "@/api/hooks";
import { Button } from "@/components/ui/button";
import { Dialog, DialogActions } from "@/components/ui/dialog";
import { Field } from "@/components/ui/field";
import { Input } from "@/components/ui/input";
import { Textarea } from "@/components/ui/textarea";
import { applyApiErrors } from "@/lib/forms";

const TEMPLATE = JSON.stringify({ paymentId: "pay_test_123", amount: 2000, currency: "INR" }, null, 2);

function parseObject(text: string): Record<string, unknown> | undefined {
  try {
    const v: unknown = JSON.parse(text);
    return v !== null && typeof v === "object" && !Array.isArray(v) ? (v as Record<string, unknown>) : undefined;
  } catch {
    return undefined;
  }
}

const schema = z.object({
  eventType: z
    .string()
    .trim()
    .max(100)
    .regex(/^[a-z0-9_]+(\.[a-z0-9_]+)*$/, "Like payment.succeeded: lower case, digits, _ and dots"),
  payload: z
    .string()
    .refine((v) => parseObject(v) !== undefined, "A JSON object, e.g. { \"amount\": 2000 }")
    .refine((v) => new TextEncoder().encode(v).length <= 60_000, "At most about 64 KB"),
  idempotencyKey: z.string().trim().max(200),
});
type Form = z.infer<typeof schema>;

/** Sends an event as the tenant's backend would, then opens it so its deliveries can be watched. */
export function SendEventDialog({ appUid, open, onClose }: { appUid: string; open: boolean; onClose: () => void }) {
  const navigate = useNavigate();
  const send = useSendEvent(appUid);
  const [formError, setFormError] = useState<string>();
  const form = useForm<Form>({
    resolver: zodResolver(schema),
    defaultValues: { eventType: "payment.succeeded", payload: TEMPLATE, idempotencyKey: "" },
  });
  const { errors } = form.formState;

  function close() {
    form.reset();
    send.reset();
    setFormError(undefined);
    onClose();
  }

  const submit = form.handleSubmit((v) => {
    setFormError(undefined);
    send.mutate(
      { eventType: v.eventType, payload: parseObject(v.payload)!, idempotencyKey: v.idempotencyKey || undefined },
      {
        onSuccess: ({ eventId }) => {
          close();
          navigate(`/events/${eventId}`);
        },
        onError: (error) => {
          if (isStatus(error, 422)) form.setError("idempotencyKey", { message: "Already used with a different body" });
          else if (isStatus(error, 409)) setFormError("A request with this idempotency key is still in progress; try again.");
          else setFormError(applyApiErrors(error, ["eventType", "payload", "idempotencyKey"], form.setError));
        },
      },
    );
  });

  return (
    <Dialog
      open={open}
      onClose={close}
      className="max-w-2xl"
      title="Send test event"
      description={`Delivered to every active endpoint of ${appUid} whose event types match.`}
    >
      <form onSubmit={submit} className="space-y-4" noValidate>
        <Field id="ev-type" label="Event type" error={errors.eventType?.message}>
          <Input id="ev-type" className="font-mono" autoFocus {...form.register("eventType")} aria-invalid={!!errors.eventType || undefined} />
        </Field>
        <Field id="ev-payload" label="Payload (JSON object)" error={errors.payload?.message}>
          <Textarea
            id="ev-payload"
            rows={10}
            spellCheck={false}
            className="font-mono text-xs"
            {...form.register("payload")}
            aria-invalid={!!errors.payload || undefined}
          />
        </Field>
        <Field
          id="ev-key"
          label="Idempotency key (optional)"
          hint="Sending again with the same key and body within 24 h returns the same event instead of a new one."
          error={errors.idempotencyKey?.message}
        >
          <Input id="ev-key" className="font-mono" placeholder="order-42-paid" {...form.register("idempotencyKey")} />
        </Field>
        {formError && <p className="text-sm text-red-700">{formError}</p>}
        <DialogActions>
          <Button type="button" variant="outline" onClick={close}>
            Cancel
          </Button>
          <Button type="submit" disabled={send.isPending}>
            {send.isPending ? "Sending…" : "Send event"}
          </Button>
        </DialogActions>
      </form>
    </Dialog>
  );
}
