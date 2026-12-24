import { getContext, setContext } from 'svelte';
import type { TimezoneNotice } from '$lib/utils/timezone-notice';

export interface ShellContext {
	readonly timezone: TimezoneNotice | null;
	readonly floatingHelp: boolean;
}

const KEY = Symbol('shell');

export const setShellContext = (shell: ShellContext) => setContext(KEY, shell);

// Undefined outside the app shell, such as in a component test.
export const getShellContext = () => getContext<ShellContext | undefined>(KEY);
