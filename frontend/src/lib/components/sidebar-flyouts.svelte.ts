const TAKEOVER_MS = 150;

// Which icon of the collapsed sidebar has its flyout open. The way from an icon to a link in its
// flyout can cross other icons, so while one is open another takes over only once the pointer
// rests on it, or at once when the open one closes.
export class SidebarFlyouts {
	openId = $state<string | null>(null);
	private nextId: string | null = null;
	private timer: ReturnType<typeof setTimeout> | undefined;

	open(id: string | null) {
		clearTimeout(this.timer);
		this.nextId = null;
		this.openId = id;
	}

	hover(id: string) {
		if (this.openId === null || this.openId === id) {
			this.open(id);
			return;
		}
		this.nextId = id;
		this.move(id);
	}

	move(id: string) {
		if (this.nextId !== id) return;
		clearTimeout(this.timer);
		this.timer = setTimeout(() => this.open(id), TAKEOVER_MS);
	}

	leave(id: string) {
		if (this.nextId !== id) return;
		clearTimeout(this.timer);
		this.nextId = null;
	}

	close(id: string) {
		if (this.openId === id) this.open(this.nextId);
	}
}
