import { api } from '$lib/api';
import type { AgentConnection } from '$lib/utils/agent-connect';

class CodingAgents {
	connections = $state<AgentConnection[]>([]);
	loaded = $state(false);
	unavailable = $state(false);
	open = $state(false);
	#pending?: AbortController;

	#cancelRefresh() {
		this.#pending?.abort();
		this.#pending = undefined;
	}

	async refresh() {
		if (this.#pending) return;
		const request = new AbortController();
		this.#pending = request;
		try {
			const list: AgentConnection[] | null = await api.get('/me/agent-connections', {
				signal: request.signal
			});
			if (request.signal.aborted) return;
			this.connections = Array.isArray(list) ? list : [];
			this.unavailable = false;
			this.loaded = true;
		} catch {
			if (!request.signal.aborted) this.unavailable = true;
		} finally {
			if (this.#pending === request) this.#pending = undefined;
		}
	}

	async remove(id: string) {
		await api.delete(`/me/agent-connections/${id}`);
		if (!this.connections.some((c) => c.id === id)) return;
		this.#cancelRefresh();
		this.connections = this.connections.filter((c) => c.id !== id);
	}

	reset() {
		this.#cancelRefresh();
		this.connections = [];
		this.loaded = false;
		this.unavailable = false;
		this.open = false;
	}
}

export const codingAgents = new CodingAgents();
