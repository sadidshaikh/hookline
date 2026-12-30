import { useEffect, useState } from "react";

export type ThemeChoice = "system" | "light" | "dark";

const KEY = "hookline-theme"; // a display preference only; nothing sensitive is ever stored
const media = window.matchMedia("(prefers-color-scheme: dark)");

function stored(): ThemeChoice {
  const v = localStorage.getItem(KEY);
  return v === "light" || v === "dark" ? v : "system";
}

function apply(choice: ThemeChoice) {
  const dark = choice === "dark" || (choice === "system" && media.matches);
  document.documentElement.classList.toggle("dark", dark);
}

/** Called once before the first render, so the page never flashes the wrong theme. */
export function initTheme() {
  apply(stored());
  media.addEventListener("change", () => apply(stored()));
}

export function useTheme(): [ThemeChoice, (c: ThemeChoice) => void] {
  const [choice, setChoice] = useState<ThemeChoice>(stored);
  useEffect(() => apply(choice), [choice]);
  return [
    choice,
    (c) => {
      if (c === "system") localStorage.removeItem(KEY);
      else localStorage.setItem(KEY, c);
      setChoice(c);
    },
  ];
}
