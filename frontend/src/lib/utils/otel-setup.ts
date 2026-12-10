import * as m from '$lib/paraglide/messages';

export type OtelTargetId =
	| 'collector'
	| 'nodejs'
	| 'go'
	| 'python'
	| 'java'
	| 'dotnet'
	| 'php'
	| 'ruby'
	| 'other';

export type OtelFramework = {
	id: string;
	label: string;
};

export type OtelTarget = {
	id: OtelTargetId;
	label: string;
	frameworks: OtelFramework[];
};

export type OtelStepLanguage =
	| 'bash'
	| 'go'
	| 'javascript'
	| 'typescript'
	| 'python'
	| 'gradle'
	| 'csharp'
	| 'ruby'
	| 'yaml';

export type OtelStep = {
	title: string;
	description?: string;
	code?: string;
	codeLanguage?: OtelStepLanguage;
	link?: { label: string; href: string };
};

export const OTEL_TARGETS: OtelTarget[] = [
	{ id: 'collector', label: 'Collector', frameworks: [] },
	{
		id: 'nodejs',
		label: 'Node.js',
		frameworks: [
			{ id: 'express', label: 'Express' },
			{ id: 'nestjs', label: 'NestJS' },
			{ id: 'fastify', label: 'Fastify' },
			{ id: 'nextjs', label: 'Next.js' },
			{ id: 'koa', label: 'Koa' },
			{
				id: 'other',
				get label() {
					return m.otel_target_other();
				}
			}
		]
	},
	{
		id: 'go',
		label: 'Go',
		frameworks: [
			{ id: 'gin', label: 'Gin' },
			{ id: 'echo', label: 'Echo' },
			{ id: 'chi', label: 'Chi' },
			{ id: 'fiber', label: 'Fiber' },
			{ id: 'mux', label: 'gorilla/mux' },
			{ id: 'nethttp', label: 'net/http' }
		]
	},
	{
		id: 'python',
		label: 'Python',
		frameworks: [
			{ id: 'django', label: 'Django' },
			{ id: 'flask', label: 'Flask' },
			{ id: 'fastapi', label: 'FastAPI' },
			{
				id: 'other',
				get label() {
					return m.otel_target_other();
				}
			}
		]
	},
	{
		id: 'java',
		label: 'Java',
		frameworks: [
			{
				id: 'agent',
				get label() {
					return m.otel_framework_any();
				}
			},
			{ id: 'spring', label: 'Spring Boot' }
		]
	},
	{ id: 'dotnet', label: '.NET', frameworks: [] },
	{
		id: 'php',
		label: 'PHP',
		frameworks: [
			{ id: 'symfony', label: 'Symfony' },
			{ id: 'laravel', label: 'Laravel' },
			{ id: 'slim', label: 'Slim' },
			{
				id: 'other',
				get label() {
					return m.otel_target_other();
				}
			}
		]
	},
	{
		id: 'ruby',
		label: 'Ruby',
		frameworks: [
			{ id: 'rails', label: 'Rails' },
			{
				id: 'other',
				get label() {
					return m.otel_target_other();
				}
			}
		]
	},
	{
		id: 'other',
		get label() {
			return m.otel_target_other();
		},
		frameworks: []
	}
];

function envBlock(backendUrl: string, token: string, extra: string[] = []): string {
	return [
		'OTEL_SERVICE_NAME=my-service',
		`OTEL_EXPORTER_OTLP_ENDPOINT=${backendUrl}/api/otel`,
		`OTEL_EXPORTER_OTLP_HEADERS=Authorization=Bearer ${token}`,
		...extra
	].join('\n');
}

function envStep(backendUrl: string, token: string, extra: string[] = [], note = ''): OtelStep {
	return {
		title: m.otel_step_configure_exporter_title(),
		description: note
			? m.otel_step_configure_exporter_desc_with_note({ note })
			: m.otel_step_configure_exporter_desc(),
		code: envBlock(backendUrl, token, extra),
		codeLanguage: 'bash'
	};
}

function collectorConfig(backendUrl: string, token: string): string {
	return `exporters:
  otlphttp:
    endpoint: "${backendUrl}/api/otel"
    headers:
      Authorization: "Bearer ${token}"

service:
  pipelines:
    traces:
      exporters: [otlphttp]
    metrics:
      exporters: [otlphttp]`;
}

const GO_BOOTSTRAP = `import (
	"context"
	"log"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracehttp"
	"go.opentelemetry.io/otel/propagation"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
)

func initTracer(ctx context.Context) *sdktrace.TracerProvider {
	exp, err := otlptracehttp.New(ctx)
	if err != nil {
		log.Fatal(err)
	}
	tp := sdktrace.NewTracerProvider(sdktrace.WithBatcher(exp))
	otel.SetTracerProvider(tp)
	otel.SetTextMapPropagator(propagation.TraceContext{})
	return tp
}`;

const GO_FRAMEWORKS: Record<string, { lib: string; snippet: string; note?: string }> = {
	gin: {
		lib: 'go.opentelemetry.io/contrib/instrumentation/github.com/gin-gonic/gin/otelgin',
		snippet: `import "go.opentelemetry.io/contrib/instrumentation/github.com/gin-gonic/gin/otelgin"

r := gin.Default()
r.Use(otelgin.Middleware("my-service"))`
	},
	echo: {
		lib: 'go.opentelemetry.io/contrib/instrumentation/github.com/labstack/echo/otelecho',
		snippet: `import "go.opentelemetry.io/contrib/instrumentation/github.com/labstack/echo/otelecho"

e := echo.New()
e.Use(otelecho.Middleware("my-service"))`
	},
	chi: {
		lib: 'github.com/riandyrn/otelchi',
		snippet: `import "github.com/riandyrn/otelchi"

r := chi.NewRouter()
r.Use(otelchi.Middleware("my-service", otelchi.WithChiRoutes(r)))`,
		get note() {
			return m.otel_go_chi_note();
		}
	},
	fiber: {
		lib: 'github.com/gofiber/contrib/v3/otel',
		snippet: `import fiberotel "github.com/gofiber/contrib/v3/otel"

app := fiber.New()
app.Use(fiberotel.Middleware())`,
		get note() {
			return m.otel_go_fiber_note();
		}
	},
	mux: {
		lib: 'go.opentelemetry.io/contrib/instrumentation/github.com/gorilla/mux/otelmux',
		snippet: `import "go.opentelemetry.io/contrib/instrumentation/github.com/gorilla/mux/otelmux"

r := mux.NewRouter()
r.Use(otelmux.Middleware("my-service"))`
	},
	nethttp: {
		lib: 'go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp',
		snippet: `import "go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"

mux := http.NewServeMux()
mux.Handle("GET /users/{id}", otelhttp.NewHandler(http.HandlerFunc(getUser), "GET /users/{id}"))
http.ListenAndServe(":8080", mux)`,
		get note() {
			return m.otel_go_nethttp_note();
		}
	}
};

const NODE_ZERO_CODE_INSTALL =
	'npm install @opentelemetry/api @opentelemetry/auto-instrumentations-node';

function nodeZeroCodeSteps(
	backendUrl: string,
	token: string,
	entrypoint: string,
	installNote: string,
	runNote: string
): OtelStep[] {
	return [
		{
			title: m.otel_step_install_sdk(),
			description: installNote,
			code: NODE_ZERO_CODE_INSTALL,
			codeLanguage: 'bash'
		},
		envStep(backendUrl, token),
		{
			title: m.otel_step_run_instrumentation(),
			description: runNote,
			code: `node --require @opentelemetry/auto-instrumentations-node/register ${entrypoint}`,
			codeLanguage: 'bash'
		}
	];
}

export function getOtelSteps(
	target: OtelTargetId,
	framework: string,
	backendUrl: string,
	token: string
): OtelStep[] {
	switch (target) {
		case 'collector':
			return [
				{
					title: m.otel_collector_add_exporter_title(),
					description: m.otel_collector_add_exporter_desc(),
					code: collectorConfig(backendUrl, token),
					codeLanguage: 'yaml'
				},
				{
					title: m.otel_collector_restart_title(),
					description: m.otel_collector_restart_desc()
				}
			];

		case 'nodejs': {
			if (framework === 'fastify') {
				return [
					{
						title: m.otel_step_install_sdk(),
						description: m.otel_node_fastify_install_desc(),
						code: 'npm install @opentelemetry/api @opentelemetry/sdk-node @opentelemetry/auto-instrumentations-node @fastify/otel',
						codeLanguage: 'bash'
					},
					{
						title: m.otel_node_create_instrumentation_js_title(),
						description: m.otel_node_create_instrumentation_js_desc(),
						code: `const { NodeSDK } = require('@opentelemetry/sdk-node');
const { getNodeAutoInstrumentations } = require('@opentelemetry/auto-instrumentations-node');
const { FastifyOtelInstrumentation } = require('@fastify/otel');

new NodeSDK({
  instrumentations: [
    getNodeAutoInstrumentations(),
    new FastifyOtelInstrumentation({ registerOnInitialization: true }),
  ],
}).start();`,
						codeLanguage: 'javascript'
					},
					envStep(backendUrl, token),
					{
						title: m.otel_step_run_instrumentation(),
						code: 'node --require ./instrumentation.js app.js',
						codeLanguage: 'bash'
					}
				];
			}
			if (framework === 'nextjs') {
				return [
					{
						title: m.otel_step_install_sdk(),
						code: 'npm install @vercel/otel',
						codeLanguage: 'bash'
					},
					{
						title: m.otel_node_create_instrumentation_ts_title(),
						description: m.otel_node_create_instrumentation_ts_desc(),
						code: `import { registerOTel } from '@vercel/otel'

export function register() {
  registerOTel({ serviceName: 'my-service' })
}`,
						codeLanguage: 'typescript'
					},
					envStep(backendUrl, token, [], m.otel_node_nextjs_env_note())
				];
			}
			if (framework === 'nestjs') {
				return nodeZeroCodeSteps(
					backendUrl,
					token,
					'dist/main.js',
					m.otel_node_nestjs_install_desc(),
					m.otel_node_nestjs_run_desc()
				);
			}
			if (framework === 'koa') {
				return nodeZeroCodeSteps(
					backendUrl,
					token,
					'app.js',
					m.otel_node_koa_install_desc(),
					m.otel_node_koa_run_desc()
				);
			}
			return nodeZeroCodeSteps(
				backendUrl,
				token,
				'app.js',
				m.otel_node_default_install_desc(),
				m.otel_node_default_run_desc()
			);
		}

		case 'go': {
			const fw = GO_FRAMEWORKS[framework] ?? GO_FRAMEWORKS.gin;
			return [
				{
					title: m.otel_step_install_sdk(),
					code: `go get go.opentelemetry.io/otel go.opentelemetry.io/otel/sdk go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracehttp ${fw.lib}`,
					codeLanguage: 'bash'
				},
				{
					title: m.otel_go_init_title(),
					description: m.otel_go_init_desc(),
					code: GO_BOOTSTRAP,
					codeLanguage: 'go'
				},
				{
					title: m.otel_go_middleware_title(),
					description: fw.note,
					code: fw.snippet,
					codeLanguage: 'go'
				},
				envStep(backendUrl, token)
			];
		}

		case 'python': {
			const runByFramework: Record<string, { cmd: string; note?: string }> = {
				django: {
					cmd: 'opentelemetry-instrument python manage.py runserver --noreload',
					note: m.otel_python_django_run_note()
				},
				flask: { cmd: 'opentelemetry-instrument flask run' },
				fastapi: {
					cmd: 'opentelemetry-instrument uvicorn main:app',
					note: m.otel_python_fastapi_run_note()
				},
				other: { cmd: 'opentelemetry-instrument python app.py' }
			};
			const run = runByFramework[framework] ?? runByFramework.other;
			return [
				{
					title: m.otel_step_install_sdk(),
					description: m.otel_python_install_desc(),
					code: 'pip install opentelemetry-distro opentelemetry-exporter-otlp-proto-http\nopentelemetry-bootstrap -a install',
					codeLanguage: 'bash'
				},
				envStep(
					backendUrl,
					token,
					['OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf'],
					m.otel_python_env_note()
				),
				{
					title: m.otel_step_run_instrumentation(),
					description: run.note,
					code: run.cmd,
					codeLanguage: 'bash'
				}
			];
		}

		case 'java': {
			if (framework === 'spring') {
				return [
					{
						title: m.otel_java_spring_starter_title(),
						description: m.otel_java_spring_starter_desc(),
						code: `implementation(platform("io.opentelemetry.instrumentation:opentelemetry-instrumentation-bom:2.28.1"))
implementation("io.opentelemetry.instrumentation:opentelemetry-spring-boot-starter")`,
						codeLanguage: 'gradle'
					},
					envStep(backendUrl, token, [], m.otel_java_spring_env_note())
				];
			}
			return [
				{
					title: m.otel_java_agent_download_title(),
					description: m.otel_java_agent_download_desc(),
					code: 'curl -L -O https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/latest/download/opentelemetry-javaagent.jar',
					codeLanguage: 'bash'
				},
				envStep(backendUrl, token),
				{
					title: m.otel_java_agent_run_title(),
					code: 'java -javaagent:./opentelemetry-javaagent.jar -jar myapp.jar',
					codeLanguage: 'bash'
				}
			];
		}

		case 'dotnet':
			return [
				{
					title: m.otel_dotnet_install_title(),
					code: `dotnet add package OpenTelemetry.Extensions.Hosting
dotnet add package OpenTelemetry.Instrumentation.AspNetCore
dotnet add package OpenTelemetry.Exporter.OpenTelemetryProtocol`,
					codeLanguage: 'bash'
				},
				{
					title: m.otel_dotnet_program_title(),
					description: m.otel_dotnet_program_desc(),
					code: `builder.Services.AddOpenTelemetry()
    .WithTracing(t => t
        .AddAspNetCoreInstrumentation()
        .AddOtlpExporter());`,
					codeLanguage: 'csharp'
				},
				envStep(
					backendUrl,
					token,
					['OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf'],
					m.otel_dotnet_env_note()
				)
			];

		case 'php': {
			const autoPackages: Record<string, string> = {
				symfony: ' open-telemetry/opentelemetry-auto-symfony',
				laravel: ' open-telemetry/opentelemetry-auto-laravel',
				slim: ' open-telemetry/opentelemetry-auto-slim',
				other: ''
			};
			const autoPackage = autoPackages[framework] ?? '';
			return [
				{
					title: m.otel_step_install_sdk(),
					description:
						framework === 'other' ? m.otel_php_install_desc_other() : m.otel_php_install_desc(),
					code: `pecl install opentelemetry
composer require open-telemetry/sdk open-telemetry/exporter-otlp php-http/guzzle7-adapter${autoPackage}`,
					codeLanguage: 'bash',
					link:
						framework === 'other'
							? {
									label: m.otel_php_registry_link(),
									href: 'https://opentelemetry.io/ecosystem/registry/?language=php&component=instrumentation'
								}
							: undefined
				},
				envStep(backendUrl, token, ['OTEL_PHP_AUTOLOAD_ENABLED=true'], m.otel_php_env_note())
			];
		}

		case 'ruby': {
			if (framework === 'rails') {
				return [
					{
						title: m.otel_ruby_install_title(),
						code: 'bundle add opentelemetry-sdk opentelemetry-exporter-otlp opentelemetry-instrumentation-rails',
						codeLanguage: 'bash'
					},
					{
						title: m.otel_ruby_rails_init_title(),
						description: m.otel_ruby_rails_init_desc(),
						code: `require 'opentelemetry/sdk'
require 'opentelemetry/exporter/otlp'
require 'opentelemetry/instrumentation/rails'

OpenTelemetry::SDK.configure do |c|
  c.use 'OpenTelemetry::Instrumentation::Rails'
end`,
						codeLanguage: 'ruby'
					},
					envStep(backendUrl, token)
				];
			}
			return [
				{
					title: m.otel_ruby_install_title(),
					code: 'bundle add opentelemetry-sdk opentelemetry-exporter-otlp opentelemetry-instrumentation-all',
					codeLanguage: 'bash'
				},
				{
					title: m.otel_ruby_configure_title(),
					description: m.otel_ruby_configure_desc(),
					code: `require 'opentelemetry/sdk'
require 'opentelemetry/exporter/otlp'
require 'opentelemetry/instrumentation/all'

OpenTelemetry::SDK.configure do |c|
  c.use_all
end`,
					codeLanguage: 'ruby'
				},
				envStep(backendUrl, token)
			];
		}

		default:
			return [
				{
					title: m.otel_other_title(),
					description: m.otel_other_desc(),
					code: envBlock(backendUrl, token, ['OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf']),
					codeLanguage: 'bash',
					link: {
						label: m.otel_other_link(),
						href: 'https://opentelemetry.io/docs/languages/'
					}
				}
			];
	}
}

const LEGACY_GO_GUIDE: Partial<Record<string, string>> = {
	gin: 'gin',
	chi: 'chi',
	fiber: 'fiber',
	stdlib: 'nethttp',
	fasthttp: 'nethttp'
};

const LEGACY_NODE_GUIDE: Partial<Record<string, string>> = {
	nextjs: 'nextjs',
	express: 'express',
	nestjs: 'nestjs',
	remix: 'other'
};

/**
 * The language and framework the setup guide opens on for a project created for the retired Go SDK or the
 * retired 1.x Node.js SDKs.
 */
export function legacyOtelGuide(
	framework: string
): { target: OtelTargetId; framework?: string } | null {
	if (framework === 'custom') return { target: 'go' };
	const goFramework = LEGACY_GO_GUIDE[framework];
	if (goFramework) return { target: 'go', framework: goFramework };
	const nodeFramework = LEGACY_NODE_GUIDE[framework];
	return nodeFramework ? { target: 'nodejs', framework: nodeFramework } : null;
}
