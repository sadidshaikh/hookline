import { Link } from "react-router";

export function NotFoundPage() {
  return (
    <section className="space-y-2">
      <h1 className="text-2xl font-semibold text-slate-900">Page not found</h1>
      <Link to="/" className="text-sm text-indigo-600 hover:underline">
        Back to the overview
      </Link>
    </section>
  );
}
