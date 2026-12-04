import type { SpanNode, SpanType } from './span-model';

// App code and the agent that only delegates stay quiet, so the spans that did the work carry the color.
const NEUTRAL = 'color-mix(in oklab, var(--foreground) 42%, var(--card))';
const NEUTRAL_ICON = 'color-mix(in oklab, var(--foreground) 60%, var(--card))';

// One fixed color of the chart palette (--chart-1..8 in routes/layout.css) per span type, spread so that a web trace
// and an AI trace both mix warm and cool. Eight colors serve nine colored types: queue and guardrail share one.
export const SPAN_TYPE_COLOR: Record<SpanType, string> = {
	server: 'var(--chart-1)',
	http: 'var(--chart-5)',
	db: 'var(--chart-3)',
	cache: 'var(--chart-8)',
	queue: 'var(--chart-4)',
	internal: NEUTRAL,
	agent: NEUTRAL,
	llm: 'var(--chart-6)',
	tool: 'var(--chart-2)',
	embed: 'var(--chart-7)',
	guard: 'var(--chart-4)'
};

export const SPAN_ERROR_COLOR = 'var(--destructive)';

// The bar's color, nudged toward the text color so a thin icon stroke stays legible in both themes.
export function spanTypeIconColor(type: SpanType): string {
	const color = SPAN_TYPE_COLOR[type];
	return color === NEUTRAL ? NEUTRAL_ICON : `color-mix(in oklab, ${color} 80%, var(--foreground))`;
}

export function spanIconColor(node: SpanNode): string {
	return node.error ? SPAN_ERROR_COLOR : spanTypeIconColor(node.type);
}

export function spanBarColor(node: SpanNode): string {
	return node.error ? SPAN_ERROR_COLOR : SPAN_TYPE_COLOR[node.type];
}

// A failed span is hatched as well as red, so it does not rest on color alone.
export function spanHatch(color: string): string {
	return `repeating-linear-gradient(-45deg, ${color} 0 2.5px, color-mix(in oklab, ${color} 30%, transparent) 2.5px 5px)`;
}

export function spanBarFill(node: SpanNode): string {
	return node.error ? spanHatch(SPAN_ERROR_COLOR) : SPAN_TYPE_COLOR[node.type];
}

// Text set on a bar: the chart colors are light enough for dark ink in both themes; the hatch is not a solid ground.
export function spanBarInk(node: SpanNode): string {
	return node.error ? 'var(--foreground)' : '#10131f';
}

// The hatch is no ground for text, a halo included: text set on a failed bar sits on a chip of the card.
export function spanBarLabelChip(node: SpanNode): string {
	return node.error
		? `background: var(--card); color: ${SPAN_ERROR_COLOR}; padding: 0 4px; border-radius: 3px; height: 12px; line-height: 12px`
		: '';
}

export function spanServiceColor(index: number): string {
	return `var(--chart-${(index % 8) + 1})`;
}
