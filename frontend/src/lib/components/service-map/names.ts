import { projectsState } from '$lib/state/projects.svelte';
import type { ServiceMapNode } from '$lib/utils/service-map';
import * as m from '$lib/paraglide/messages';

type NodeName = {
	title: string;
	project: string;
};

export function serviceMapNames(nodes: readonly ServiceMapNode[]): Map<string, NodeName> {
	return new Map(
		nodes.map((node) => {
			const project = projectsState.projects.find((p) => p.id === node.projectId)?.name ?? '';
			const title =
				node.name || (node.kind === 'service' ? project : (node.system ?? '')) || node.kind;
			return [node.id, { title, project }];
		})
	);
}

export function callsLabel(calls: number): string {
	return calls === 1
		? m.spans_map_calls_one()
		: m.spans_map_calls_many({ count: calls.toLocaleString() });
}
