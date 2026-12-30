<script lang="ts">
	import * as Sidebar from '$lib/components/ui/sidebar';
	import AppSidebar from '$lib/components/app-sidebar.svelte';

	let { open }: { open: boolean } = $props();
</script>

<Sidebar.SidebarProvider {open}>
	<AppSidebar
		onAddProject={() => {}}
		onEditProject={() => {}}
		onLogout={() => {}}
		pickerOpen={false}
	/>
</Sidebar.SidebarProvider>
