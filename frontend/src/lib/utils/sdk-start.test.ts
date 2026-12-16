import { describe, expect, it } from 'vitest';
import type { Framework } from '$lib/state/projects.svelte';
import {
	getCodeLanguage,
	getFrameworkCode,
	getInstallCommand,
	getInstallLanguage,
	getInstallNote,
	getTestingRouteCode2
} from './framework-code';
import { getOtelSteps, OTEL_TARGETS } from './otel-setup';
import {
	getStartCode,
	getStartConfigFiles,
	getStartVariants,
	usesStartApi,
	xcconfigValue
} from './sdk-start';

const CLOUD = 'https://cloud.tracewayapp.com';
const SELF_HOSTED = 'https://traceway.acme.test';
const TOKEN = 'abc123token';

const START_FRAMEWORKS: Framework[] = [
	'react',
	'svelte',
	'vuejs',
	'jquery',
	'flutter',
	'android',
	'ios',
	'react-native'
];

function everything(framework: Framework, backendUrl: string): string {
	return [
		getFrameworkCode(framework, TOKEN, backendUrl),
		...getStartConfigFiles(framework, TOKEN, backendUrl).map((f) => f.code)
	].join('\n');
}

describe('start snippets', () => {
	it.each(START_FRAMEWORKS)('%s uses token and no connection string', (framework) => {
		expect(usesStartApi(framework)).toBe(true);
		for (const backendUrl of [CLOUD, SELF_HOSTED]) {
			const text = everything(framework, backendUrl);
			expect(text).not.toContain('/api/report');
			expect(text).not.toMatch(/connectionString/i);
			expect(text).not.toContain(`${TOKEN}@`);
			expect(text).toContain('TRACEWAY_TOKEN');
			expect(text).toContain(TOKEN);
		}
	});

	it.each(START_FRAMEWORKS)('%s names the server only off Traceway Cloud', (framework) => {
		for (const cloud of [CLOUD, `${CLOUD}/`, `${CLOUD}/api/report`]) {
			const text = everything(framework, cloud);
			expect(text).not.toMatch(/baseUrl/);
			expect(text).not.toContain('TRACEWAY_URL');
			expect(text).not.toContain('cloud.tracewayapp.com');
		}
		const selfHosted = everything(framework, `${SELF_HOSTED}/`);
		expect(selfHosted).toMatch(/baseUrl/);
		expect(selfHosted).toContain('TRACEWAY_URL');
	});

	it('reads the browser token from the framework public variable', () => {
		const cases: [Framework, string, string][] = [
			['react', 'token={import.meta.env.VITE_TRACEWAY_TOKEN}', 'VITE_TRACEWAY_TOKEN=abc123token'],
			['vuejs', 'token: import.meta.env.VITE_TRACEWAY_TOKEN,', 'VITE_TRACEWAY_TOKEN=abc123token'],
			['jquery', 'token: import.meta.env.VITE_TRACEWAY_TOKEN,', 'VITE_TRACEWAY_TOKEN=abc123token'],
			['svelte', 'token: PUBLIC_TRACEWAY_TOKEN,', 'PUBLIC_TRACEWAY_TOKEN=abc123token']
		];
		for (const [framework, code, env] of cases) {
			expect(getStartCode(framework, CLOUD)).toContain(code);
			const [file] = getStartConfigFiles(framework, TOKEN, CLOUD);
			expect(file.code).toBe(env);
			expect(file.secret).toBe(true);
		}
		expect(getStartConfigFiles('svelte', TOKEN, SELF_HOSTED)[0].code).toBe(
			'PUBLIC_TRACEWAY_TOKEN=abc123token\nPUBLIC_TRACEWAY_URL=https://traceway.acme.test'
		);
		expect(getStartCode('svelte', SELF_HOSTED)).toContain(
			'import { PUBLIC_TRACEWAY_TOKEN, PUBLIC_TRACEWAY_URL } from "$env/static/public";'
		);
		expect(getStartCode('react', SELF_HOSTED)).toContain(
			'baseUrl={import.meta.env.VITE_TRACEWAY_URL}'
		);
	});

	it('starts the mobile SDKs with the section 16 calls', () => {
		expect(getStartCode('flutter', CLOUD)).toContain(
			"Traceway.run(\n    token: const String.fromEnvironment('TRACEWAY_TOKEN'),"
		);
		expect(getStartCode('flutter', SELF_HOSTED)).toContain(
			"baseUrl: const String.fromEnvironment('TRACEWAY_URL'),"
		);
		expect(getStartCode('android', CLOUD)).toContain(
			'Traceway.init(\n            this,\n            TracewayOptions(\n                token = BuildConfig.TRACEWAY_TOKEN,'
		);
		expect(getStartCode('android', SELF_HOSTED)).toContain('baseUrl = BuildConfig.TRACEWAY_URL,');
		expect(getStartCode('ios', CLOUD)).toContain(
			'Traceway.initialize(\n            token: info?["TracewayToken"] as? String ?? "",'
		);
		expect(getStartCode('ios', SELF_HOSTED)).toContain(
			'baseUrl: info?["TracewayURL"] as? String ?? "",'
		);
	});

	it('starts React Native from the token, with the server only off Traceway Cloud', () => {
		expect(getFrameworkCode('react-native', TOKEN, CLOUD)).toContain(
			'    <TracewayProvider token={process.env.EXPO_PUBLIC_TRACEWAY_TOKEN}>\n      <RootNavigator />'
		);
		expect(getFrameworkCode('react-native', TOKEN, `${SELF_HOSTED}/`)).toContain(
			'      token={process.env.EXPO_PUBLIC_TRACEWAY_TOKEN}\n      baseUrl={process.env.EXPO_PUBLIC_TRACEWAY_URL}'
		);
		const files = getStartConfigFiles('react-native', TOKEN, SELF_HOSTED);
		expect(files.map((f) => f.title)).toEqual(['.env.local']);
		expect(files[0].code).toBe(
			'EXPO_PUBLIC_TRACEWAY_TOKEN=abc123token\nEXPO_PUBLIC_TRACEWAY_URL=https://traceway.acme.test'
		);
		expect(getStartConfigFiles('react-native', TOKEN, CLOUD)[0].code).toBe(
			'EXPO_PUBLIC_TRACEWAY_TOKEN=abc123token'
		);
	});

	it('leaves the version to the Android and iOS SDKs, which read the app’s own', () => {
		for (const framework of ['android', 'ios'] as const) {
			for (const backendUrl of [CLOUD, SELF_HOSTED]) {
				expect(getStartCode(framework, backendUrl)).not.toMatch(/version/i);
			}
		}
		// Flutter has no version of the app to read at start.
		expect(getStartCode('flutter', CLOUD)).toContain("version: '1.0.0',");
	});

	it('gives a React project the Next.js spelling as a second variant', () => {
		expect(getStartVariants('react')).toEqual([
			{ id: 'vite', label: 'Vite' },
			{ id: 'nextjs', label: 'Next.js' }
		]);
		for (const framework of START_FRAMEWORKS.filter((f) => f !== 'react')) {
			expect(getStartVariants(framework)).toEqual([]);
		}

		const [cloudEnv] = getStartConfigFiles('react', TOKEN, CLOUD, 'nextjs');
		expect(cloudEnv.title).toBe('.env.local');
		expect(cloudEnv.code).toBe('NEXT_PUBLIC_TRACEWAY_TOKEN=abc123token');
		expect(cloudEnv.secret).toBe(true);
		const cloud = getFrameworkCode('react', TOKEN, CLOUD, 'nextjs');
		expect(cloud).toContain('// app/layout.tsx');
		expect(cloud).toContain('<TracewayProvider token={process.env.NEXT_PUBLIC_TRACEWAY_TOKEN}>');
		expect(cloud).not.toContain('baseUrl');

		expect(getStartConfigFiles('react', TOKEN, SELF_HOSTED, 'nextjs')[0].code).toBe(
			'NEXT_PUBLIC_TRACEWAY_TOKEN=abc123token\nNEXT_PUBLIC_TRACEWAY_URL=https://traceway.acme.test'
		);
		const selfHosted = getFrameworkCode('react', TOKEN, SELF_HOSTED, 'nextjs');
		expect(selfHosted).toContain('baseUrl={process.env.NEXT_PUBLIC_TRACEWAY_URL}');
		for (const text of [cloud, selfHosted]) {
			expect(text).not.toContain('import.meta.env');
			expect(text).not.toContain('VITE_');
		}

		// Vite stays what a React project shows first, and the only spelling of the other frameworks.
		expect(getFrameworkCode('react', TOKEN, CLOUD)).toBe(
			getFrameworkCode('react', TOKEN, CLOUD, 'vite')
		);
		expect(getFrameworkCode('react', TOKEN, CLOUD)).toContain(
			'import.meta.env.VITE_TRACEWAY_TOKEN'
		);
		expect(getFrameworkCode('vuejs', TOKEN, CLOUD, 'nextjs')).toBe(
			getFrameworkCode('vuejs', TOKEN, CLOUD)
		);
		expect(getStartConfigFiles('vuejs', TOKEN, CLOUD, 'nextjs')).toEqual(
			getStartConfigFiles('vuejs', TOKEN, CLOUD)
		);
	});

	it('wires the mobile token through files the build reads', () => {
		const flutter = getStartConfigFiles('flutter', TOKEN, SELF_HOSTED);
		expect(flutter[0].code).toBe(
			'TRACEWAY_TOKEN=abc123token\nTRACEWAY_URL=https://traceway.acme.test'
		);
		expect(flutter[1].code).toContain('--dart-define-from-file=.env');

		const android = getStartConfigFiles('android', TOKEN, SELF_HOSTED);
		expect(android.map((f) => f.title)).toEqual(['local.properties', 'app/build.gradle.kts']);
		expect(android[0].code).toBe(
			'TRACEWAY_TOKEN=abc123token\nTRACEWAY_URL=https://traceway.acme.test'
		);
		expect(android[1].code).toContain(
			'buildConfigField("String", "TRACEWAY_TOKEN", "\\"${localProperties.getProperty("TRACEWAY_TOKEN", "")}\\"")'
		);
		expect(android[1].code).toContain('"TRACEWAY_URL"');
		expect(android[1].code).toContain('isCoreLibraryDesugaringEnabled = true');
		expect(android[1].code).toContain(
			'coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")'
		);
		expect(getStartConfigFiles('android', TOKEN, CLOUD)[1].code).not.toContain('TRACEWAY_URL');

		const ios = getStartConfigFiles('ios', TOKEN, SELF_HOSTED);
		expect(ios.map((f) => f.title)).toEqual(['Traceway.xcconfig', 'Info.plist']);
		expect(ios[0].code).toContain('TRACEWAY_TOKEN = abc123token');
		// A bare "//" would cut the value to "https:" in an .xcconfig file.
		expect(ios[0].code).toContain('TRACEWAY_URL = https:/$()/traceway.acme.test');
		expect(ios[1].code).toContain('<string>$(TRACEWAY_TOKEN)</string>');
		expect(ios[1].code).toContain('<key>TracewayURL</key>');
		expect(getStartConfigFiles('ios', TOKEN, CLOUD)[1].code).not.toContain('TracewayURL');
	});

	it('uses Svelte 5 syntax', () => {
		const svelte = getStartCode('svelte', CLOUD);
		expect(svelte).toContain('let { children } = $props();');
		expect(svelte).toContain('{@render children()}');
		expect(svelte).not.toContain('<slot');
		expect(svelte).not.toContain('on:');
	});

	it('hands a bundled jQuery to the jQuery SDK', () => {
		for (const backendUrl of [CLOUD, SELF_HOSTED]) {
			const jquery = getStartCode('jquery', backendUrl);
			expect(jquery).toContain('import $ from "jquery";');
			expect(jquery).toContain('  jQuery: $,\n});');
		}
	});

	it('highlights Dart, Kotlin and Swift as themselves', () => {
		expect(getCodeLanguage('flutter')).toBe('dart');
		expect(getCodeLanguage('android')).toBe('kotlin');
		expect(getCodeLanguage('ios')).toBe('swift');
		expect(getCodeLanguage('react')).toBe('javascript');
		expect(getInstallLanguage('android')).toBe('kotlin');
		expect(getInstallLanguage('ios')).toBe('swift');
		expect(getInstallLanguage('flutter')).toBe('bash');
		expect(getInstallLanguage('react')).toBe('bash');
		expect(getStartConfigFiles('android', TOKEN, CLOUD)[1].language).toBe('kotlin');
	});

	it('falls back to a placeholder without a token', () => {
		expect(getStartConfigFiles('react', '', CLOUD)[0].code).toBe('VITE_TRACEWAY_TOKEN=YOUR_TOKEN');
	});

	it('escapes every // for xcconfig', () => {
		expect(xcconfigValue('http://localhost:8082')).toBe('http:/$()/localhost:8082');
		expect(xcconfigValue('abc')).toBe('abc');
	});
});

describe('install lines', () => {
	it('pins the browser and React Native packages to the JavaScript release', () => {
		expect(getInstallCommand('react')).toBe('npm install @tracewayapp/react@2.2.0');
		expect(getInstallCommand('svelte')).toBe('npm install @tracewayapp/svelte@2.2.0');
		expect(getInstallCommand('vuejs')).toBe('npm install @tracewayapp/vue@2.2.0');
		expect(getInstallCommand('jquery')).toBe('npm install @tracewayapp/jquery@2.2.0');
		expect(getInstallCommand('react-native')).toBe(
			'npm install @tracewayapp/react-native@2.2.0\ncd ios && USE_FRAMEWORKS=dynamic pod install'
		);
	});

	it('keeps the Flutter, Android and iOS versions independent of the JavaScript release', () => {
		expect(getInstallCommand('flutter')).toBe("flutter pub add 'traceway:^2.1.0'");
		expect(getInstallCommand('android')).toBe('implementation("com.tracewayapp:traceway:2.1.0")');
		expect(getInstallCommand('ios')).toBe(
			'.package(url: "https://github.com/tracewayapp/traceway-ios.git", from: "2.1.0")'
		);
	});

	it('leaves Next.js setup to the React and OpenTelemetry guides', () => {
		expect(getInstallCommand('nextjs')).toBe('');
		expect(usesStartApi('nextjs')).toBe(false);
		expect(getTestingRouteCode2('nextjs')).toBe('');
		expect(getStartConfigFiles('nextjs', TOKEN, CLOUD)).toEqual([]);
	});

	it('say what the React Native install needs beyond the command', () => {
		const note = getInstallNote('react-native');
		expect(note).toContain('rebuild the app');
		expect(note).toContain('development build');
		expect(note).toContain('Expo Go');
		for (const framework of ['react', 'flutter', 'android', 'ios', 'opentelemetry'] as const) {
			expect(getInstallNote(framework)).toBe('');
		}
	});
});

describe('frameworks outside the start API', () => {
	it('keep the OTLP setup without /api/report', () => {
		for (const framework of ['laravel', 'django', 'symfony', 'opentelemetry'] as Framework[]) {
			expect(usesStartApi(framework)).toBe(false);
			expect(getFrameworkCode(framework, TOKEN, SELF_HOSTED)).not.toContain('/api/report');
		}
		expect(getFrameworkCode('laravel', TOKEN, `${SELF_HOSTED}/`)).toContain(
			'OTEL_EXPORTER_OTLP_ENDPOINT=https://traceway.acme.test/api/otel'
		);
		for (const target of OTEL_TARGETS) {
			for (const framework of [{ id: '' }, ...target.frameworks]) {
				for (const step of getOtelSteps(target.id, framework.id, SELF_HOSTED, TOKEN)) {
					expect(`${step.title} ${step.description ?? ''} ${step.code ?? ''}`).not.toContain(
						'/api/report'
					);
				}
			}
		}
	});

	it('have no Node.js snippet: those projects get the OpenTelemetry guide', () => {
		for (const framework of ['nestjs', 'express', 'remix'] as Framework[]) {
			expect(getFrameworkCode(framework, TOKEN, SELF_HOSTED)).toBe('');
			expect(getInstallCommand(framework)).toBe('');
		}
	});
});
