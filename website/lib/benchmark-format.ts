import type { ModelKey, RunKind } from "@/lib/benchmarks";

// One palette slot per model, in a fixed order: a model keeps its color
// whatever else is on the chart.
export const MODEL_COLOR: Record<ModelKey, string> = {
  opus: "var(--series-3)",
  "astra-6.2": "var(--series-4)",
  haiku: "var(--series-1)",
  luna: "var(--series-5)",
  "deepseek-flash": "var(--series-6)",
  "deepseek-flash-opencode": "var(--series-2)",
  "qwen-27b": "var(--series-7)",
  fable: "var(--series-8)",
};

export const KIND_LABEL: Record<RunKind, string> = {
  pass: "Pass",
  trajectory: "Right answer, missed a required step",
  wrong: "Wrong answer or ungrounded evidence",
  budget: "Stopped at its budget",
};

export function rate(pass: number, runs: number) {
  return Math.round((100 * pass) / runs);
}

export function formatPp(pp: number) {
  if (pp === 0) return "±0pp";
  return `${pp > 0 ? "+" : "−"}${Math.abs(pp)}pp`;
}

export function formatUsd(usd: number) {
  if (usd >= 1) return `$${usd.toFixed(2)}`;
  if (usd >= 0.01) return `$${usd.toFixed(3)}`;
  return `$${usd.toFixed(4)}`;
}

export function numberWord(n: number) {
  const words = ["zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten"];
  return words[n] ?? String(n);
}
