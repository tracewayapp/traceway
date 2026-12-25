// `page` from $app/state for components that follow the URL. Assign `page.url` to navigate.
class Page {
	url = $state.raw(new URL('http://localhost/logs?projectId=p1'));
}
export const page = new Page();
