import { zodResolver } from "@hookform/resolvers/zod";
import { useState } from "react";
import { useForm } from "react-hook-form";
import { useNavigate } from "react-router";
import { z } from "zod";
import { isStatus } from "@/api/client";
import { useCreateApp } from "@/api/hooks";
import { Button } from "@/components/ui/button";
import { Dialog, DialogActions } from "@/components/ui/dialog";
import { Field } from "@/components/ui/field";
import { Input } from "@/components/ui/input";
import { applyApiErrors } from "@/lib/forms";

// The API's rules (openapi `POST /v1/apps`), checked before sending.
const schema = z.object({
  name: z.string().trim().min(1, "Give it a name").max(200),
  uid: z
    .string()
    .trim()
    .regex(/^[a-z0-9][a-z0-9_-]{0,63}$/, "Lower-case letters, digits, - and _; starts with a letter or digit; up to 64"),
});
type Form = z.infer<typeof schema>;

function suggestUid(name: string): string {
  return name
    .toLowerCase()
    .replace(/[^a-z0-9_-]+/g, "-")
    .replace(/^[-_]+|-+$/g, "")
    .slice(0, 64);
}

export function CreateAppDialog({ open, onClose }: { open: boolean; onClose: () => void }) {
  const navigate = useNavigate();
  const create = useCreateApp();
  const [formError, setFormError] = useState<string>();
  const form = useForm<Form>({ resolver: zodResolver(schema), defaultValues: { name: "", uid: "" } });
  const { errors } = form.formState;

  function close() {
    form.reset();
    create.reset();
    setFormError(undefined);
    onClose();
  }

  const submit = form.handleSubmit((values) => {
    setFormError(undefined);
    create.mutate(values, {
      onSuccess: (app) => {
        close();
        navigate(`/apps/${app.uid}`);
      },
      onError: (error) => {
        if (isStatus(error, 409)) form.setError("uid", { message: "An application with this uid already exists" });
        else setFormError(applyApiErrors(error, ["uid", "name"], form.setError));
      },
    });
  });

  return (
    <Dialog
      open={open}
      onClose={close}
      title="Create application"
      description="An application is one of your customers. Its endpoints receive the events you send for it."
    >
      <form onSubmit={submit} className="space-y-4" noValidate>
        <Field id="app-name" label="Name" error={errors.name?.message}>
          <Input
            id="app-name"
            placeholder="ShoeStore"
            autoFocus
            {...form.register("name", {
              onChange: (e) => {
                if (!form.getFieldState("uid").isDirty) form.setValue("uid", suggestUid(e.target.value));
              },
            })}
            aria-invalid={!!errors.name || undefined}
          />
        </Field>
        <Field
          id="app-uid"
          label="uid"
          hint="Your own id for it, used in API paths (/v1/apps/{uid}). Can't be changed later."
          error={errors.uid?.message}
        >
          <Input
            id="app-uid"
            className="font-mono"
            placeholder="shoestore"
            {...form.register("uid")}
            aria-invalid={!!errors.uid || undefined}
          />
        </Field>
        {formError && <p className="text-sm text-red-700">{formError}</p>}
        <DialogActions>
          <Button type="button" variant="outline" onClick={close}>
            Cancel
          </Button>
          <Button type="submit" disabled={create.isPending}>
            {create.isPending ? "Creating…" : "Create application"}
          </Button>
        </DialogActions>
      </form>
    </Dialog>
  );
}
