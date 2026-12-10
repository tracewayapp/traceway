import tailwindcss from '@tailwindcss/vite';
import { sveltekit } from '@sveltejs/kit/vite';
import { paraglideVitePlugin } from '@inlang/paraglide-js';
import { defineConfig, loadEnv } from 'vite';
import type { Plugin } from 'vite';
import { readFileSync, existsSync } from 'fs';
import path from 'path';

const pkg = JSON.parse(readFileSync('./package.json', 'utf-8'));

const billingPath = process.env.BILLING_PATH;
const resolvedBillingPath = billingPath ? path.resolve(import.meta.dirname, billingPath) : null;
const billingExists = resolvedBillingPath && existsSync(resolvedBillingPath);

function stubBillingImports(): Plugin {
	// An existing extension may implement only the slots it needs.
	const optionalSlots = ['ai-sre-page.svelte', 'issue-actions-slot.svelte'];
	const missingSlots = new Set(
		resolvedBillingPath
			? optionalSlots.flatMap((name) => {
					const file = path.join(resolvedBillingPath, name);
					return existsSync(file) ? [] : [file, '$billing/' + name];
				})
			: []
	);
	return {
		name: 'stub-billing-imports',
		enforce: 'pre',
		resolveId(id) {
			if ((!billingExists && id.startsWith('$billing/')) || missingSlots.has(id)) {
				return '\0virtual:billing-stub';
			}
		},
		load(id) {
			if (id === '\0virtual:billing-stub') {
				return 'export default null';
			}
		}
	};
}

function injectBillingSource(): Plugin {
	return {
		name: 'inject-billing-source',
		enforce: 'pre',
		transform(code, id) {
			// Quote-agnostic: prettier (singleQuote) rewrites the placeholder's quotes in CSS
			const placeholder = /@source\s+(['"])\$BILLING_PATH\1;?/;
			if (id.endsWith('.css') && placeholder.test(code)) {
				if (billingExists) {
					return code.replace(placeholder, `@source "${resolvedBillingPath}";`);
				} else {
					return code.replace(placeholder, '');
				}
			}
		}
	};
}

export default defineConfig(({ mode }) => {
	const env = loadEnv(mode, process.cwd(), '');

	return {
		plugins: [
			paraglideVitePlugin({
				project: './project.inlang',
				outdir: './src/lib/paraglide'
			}),
			stubBillingImports(),
			injectBillingSource(),
			tailwindcss(),
			sveltekit()
		],
		define: {
			__APP_VERSION__: JSON.stringify(env.PUBLIC_APP_VERSION || pkg.version),
			__CLOUD_MODE__: env.CLOUD_MODE,
			__BILLING_AVAILABLE__: billingExists,
			__TRACEWAY_URL__: JSON.stringify(env.TRACEWAY_URL || ''),
			__TURNSTILE_SITE_KEY__: JSON.stringify(env.PUBLIC_TURNSTILE_SITE_KEY || '')
		},
		build: {
			sourcemap: 'hidden'
		},
		resolve: {
			// Billing extension files live outside this tree and resolve their packages from here. The browser SDK
			// keeps its client in module state, so a second copy would have no session.
			dedupe: [
				'd3-scale',
				'd3-array',
				'@lucide/svelte',
				'svelte',
				'svelte-sonner',
				'@tracewayapp/frontend'
			]
		},
		optimizeDeps: {
			// @milkdown/crepe is dynamically imported; pre-bundle it so the first
			// editor open doesn't trigger a mid-session re-optimization page reload
			// that strands the editor on its loading state.
			include: ['d3-scale', 'd3-array', '@lucide/svelte', 'svelte-sonner', '@milkdown/crepe'],
			// The source-map setup page shows an `import ... from
			// "@tracewayapp/bundler-plugin/vite"` snippet as text. Vite's dependency
			// scanner regex-matches it as a real import and fails the whole
			// pre-bundling scan because the package is not a dependency here.
			exclude: ['@tracewayapp/bundler-plugin']
		},
		server: {
			proxy: {
				'/api': {
					target: env.TRACEWAY_API_PROXY || 'http://localhost:8082',
					changeOrigin: true
					// rewrite: (path) => path.replace(/^\/api/, '')
				}
			}
		}
	};
});
