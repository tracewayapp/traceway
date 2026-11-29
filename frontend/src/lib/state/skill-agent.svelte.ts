import { DEFAULT_SKILL_AGENT, SKILL_AGENTS, skillAgentById } from '$lib/utils/skill-agents';

const STORAGE_KEY = 'traceway_skill_agent';

function readStoredId(): string {
	try {
		const saved = localStorage.getItem(STORAGE_KEY);
		if (SKILL_AGENTS.some((a) => a.id === saved)) return saved as string;
	} catch {
		// storage can be blocked; the default agent is used
	}
	return DEFAULT_SKILL_AGENT.id;
}

class SkillAgentState {
	id = $state(readStoredId());
	agent = $derived(skillAgentById(this.id));

	select(id: string) {
		this.id = skillAgentById(id).id;
		try {
			localStorage.setItem(STORAGE_KEY, this.id);
		} catch {
			// the choice still holds for this page
		}
	}
}

export const skillAgentState = new SkillAgentState();
