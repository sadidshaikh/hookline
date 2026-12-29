export function Logo() {
  return (
    <span className="flex items-center gap-2 font-semibold text-slate-900">
      <img src={`${import.meta.env.BASE_URL}favicon.svg`} alt="" className="size-6" />
      Hookline
    </span>
  );
}
