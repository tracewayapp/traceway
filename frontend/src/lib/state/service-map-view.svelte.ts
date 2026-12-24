import type { ServiceMapStyle } from '$lib/utils/service-map';

const STORAGE_KEY = 'traceway_service_map_view';

type Stored = { style?: ServiceMapStyle; moving?: boolean };

function read(): Stored {
	try {
		const saved = JSON.parse(localStorage.getItem(STORAGE_KEY) ?? 'null') ?? {};
		return {
			style: saved.style === 'tiles' ? 'tiles' : undefined,
			moving: typeof saved.moving === 'boolean' ? saved.moving : undefined
		};
	} catch {
		return {};
	}
}

const reducedMotion =
	typeof window !== 'undefined' && typeof window.matchMedia === 'function'
		? window.matchMedia('(prefers-reduced-motion: reduce)')
		: null;

// How this browser draws service maps, the one of the organization and the one of a trace.
class ServiceMapView {
	#stored = $state<Stored>(read());
	#reduced = $state(reducedMotion?.matches ?? true);

	constructor() {
		reducedMotion?.addEventListener('change', (event) => (this.#reduced = event.matches));
	}

	get style(): ServiceMapStyle {
		return this.#stored.style ?? 'cards';
	}

	set style(style: ServiceMapStyle) {
		this.#save({ ...this.#stored, style });
	}

	// The system's setting decides until the user presses the button.
	get moving(): boolean {
		return this.#stored.moving ?? !this.#reduced;
	}

	set moving(moving: boolean) {
		this.#save({ ...this.#stored, moving });
	}

	#save(next: Stored) {
		this.#stored = next;
		try {
			localStorage.setItem(STORAGE_KEY, JSON.stringify(next));
		} catch {
			// the choice still holds for this page
		}
	}
}

export const serviceMapView = new ServiceMapView();
