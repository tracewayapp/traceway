const PALETTE_SIZE = 8;

// A project keeps its color whatever is filtered out around it. Past the palette they share a neutral one, since a
// repeated color would name the wrong project.
export function projectColor(projects: readonly { id: string }[], id: string): string {
	const index = projects.findIndex((project) => project.id === id);
	return index >= 0 && index < PALETTE_SIZE
		? `var(--chart-${index + 1})`
		: 'var(--muted-foreground)';
}
