<script lang="ts">
	import { untrack } from 'svelte';
	import { api } from '$lib/api';
	import * as Card from '$lib/components/ui/card';
	import { Button } from '$lib/components/ui/button';
	import { edgeKey, type ServiceMap } from '$lib/utils/service-map';
	import type { Span } from '$lib/types/spans';
	import ServiceMapControls from './service-map-controls.svelte';
	import ServiceMapGraph from './service-map-graph.svelte';
	import * as m from '$lib/paraglide/messages';

	interface Props {
		traceId: string;
		at: string;
		projectId?: string;
		spans: Span[];
		onOpenSpan: (spanId: string) => void;
	}

	let { traceId, at, projectId, spans, onOpenSpan }: Props = $props();

	let map = $state.raw<ServiceMap | null>(null);
	let failed = $state(false);
	let selected = $state<string | null>(null);
	let generation = 0;

	async function load() {
		const request = ++generation;
		map = null;
		failed = false;
		selected = null;
		try {
			const found: ServiceMap = await api.get(
				`/spans/traces/${traceId}/service-map?at=${encodeURIComponent(at)}`,
				{ projectId }
			);
			if (request === generation) map = found;
		} catch (e) {
			if (request !== generation) return;
			console.error(e);
			failed = true;
		}
	}

	$effect(() => {
		if (traceId && at) untrack(load);
		return () => {
			generation++;
		};
	});

	function spanOf(key: string): string | undefined {
		const edge = map?.edges.find((candidate) => edgeKey(candidate) === key);
		if (edge) return edge.spanId;
		const node = map?.nodes.find((candidate) => candidate.id === key);
		if (node?.kind !== 'service')
			return map?.edges.find((candidate) => candidate.to === key)?.spanId;
		const own = spans.filter(
			(span) => span.projectId === node.projectId && (span.serviceName ?? '') === node.name
		);
		return own.reduce<Span | undefined>(
			(first, span) => (!first || span.startTime < first.startTime ? span : first),
			undefined
		)?.spanId;
	}

	function select(key: string) {
		selected = selected === key ? null : key;
		const spanId = selected ? spanOf(selected) : undefined;
		if (spanId) onOpenSpan(spanId);
	}
</script>

{#if failed || (map && map.edges.length > 0)}
	<Card.Root>
		<Card.Header class="max-sm:!grid-cols-1">
			<Card.Title>{m.spans_trace_map_title()}</Card.Title>
			<Card.Description>{m.spans_trace_map_desc()}</Card.Description>
			{#if map}
				<Card.Action
					class="max-sm:col-start-1 max-sm:row-span-1 max-sm:row-start-3 max-sm:mt-2 max-sm:justify-self-stretch"
				>
					<ServiceMapControls />
				</Card.Action>
			{/if}
		</Card.Header>
		<Card.Content>
			{#if map}
				<ServiceMapGraph {map} {selected} onSelect={select} single />
				{#if map.truncated}
					<p class="mt-2 text-sm text-muted-foreground">{m.spans_trace_map_truncated()}</p>
				{/if}
			{:else}
				<div class="flex items-center gap-3 text-sm text-muted-foreground">
					{m.spans_trace_map_error()}
					<Button variant="outline" size="sm" onclick={load}>{m.spans_trace_map_retry()}</Button>
				</div>
			{/if}
		</Card.Content>
	</Card.Root>
{/if}
