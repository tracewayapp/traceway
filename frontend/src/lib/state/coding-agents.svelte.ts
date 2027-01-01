import { api } from '$lib/api';
import type { AgentConnection } from '$lib/utils/agent-connect';

class CodingAgents {
	connections = $state<AgentConnection[]>([]);
	loaded = $state(false);
	unavailable = $state(false);
	open = $state(false);
	#busy = false;
	// Counts up when the list changes here, so an answer that was already on its way is dropped.
	#changes = 0;

	async refresh() {
		if (this.#busy) return;
		this.#busy = true;
		const changes = this.#changes;
		try {
			const list: AgentConnection[] | null = await api.get('/me/agent-connections');
			if (changes !== this.#changes) return;
			this.connections = Array.isArray(list) ? list : [];
			this.unavailable = false;
			this.loaded = true;
		} catch {
			if (changes === this.#changes) this.unavailable = true;
		} finally {
			this.#busy = false;
		}
	}

	async remove(id: string) {
		await api.delete(`/me/agent-connections/${id}`);
		this.#changes++;
		this.connections = this.connections.filter((c) => c.id !== id);
	}

	reset() {
		this.#changes++;
		this.connections = [];
		this.loaded = false;
		this.unavailable = false;
		this.open = false;
	}
}

export const codingAgents = new CodingAgents();
