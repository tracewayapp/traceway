import Link from "next/link";

// Same guides, order and logos as the backend integrations table in the repository README.
const GROUPS = [
  {
    title: "JavaScript and TypeScript",
    items: [
      { name: "Node.js", sub: "Express, Fastify, Koa, plain HTTP", icon: "/node.png", href: "/client/otel/nodejs" },
      { name: "NestJS", sub: "Node.js auto-instrumentation", icon: "/nestjs.png", href: "/client/otel/nestjs" },
      { name: "Next.js", sub: "The server side", icon: "/nextjs.png", href: "/client/otel/nextjs" },
      { name: "Hono", sub: "On Node.js", icon: "/hono.png", href: "/client/otel/hono" },
      { name: "Cloudflare Workers", sub: "Built-in export, no SDK", icon: "/cloudflare.png", href: "/client/otel/cloudflare" },
    ],
  },
  {
    title: "Python and PHP",
    items: [
      { name: "Python", sub: "FastAPI, Flask, any WSGI or ASGI app", icon: "/python.png", href: "/client/otel/python" },
      { name: "Django", sub: "Django 4.2, 5 and 6", icon: "/django.png", href: "/client/otel/django" },
      { name: "PHP", sub: "Plain PHP, Slim and other frameworks", icon: "/php.png", href: "/client/otel/php" },
      { name: "Symfony", sub: "The traceway/opentelemetry-symfony bundle", icon: "/symfony.png", href: "/client/otel/symfony" },
      { name: "Laravel", sub: "keepsuit/laravel-opentelemetry", icon: "/laravel.png", href: "/client/otel/laravel" },
    ],
  },
  {
    title: "Other languages",
    items: [
      { name: "Go", sub: "net/http, Gin, Echo, Chi", icon: "/go.png", href: "/client/otel/go" },
      { name: "Java", sub: "Spring Boot with the Java agent", icon: "/java.png", href: "/client/otel/java" },
      { name: "C# / .NET", sub: "ASP.NET Core", icon: "/csharp.png", href: "/client/otel/dotnet" },
      { name: "Rust", sub: "axum", icon: "/rust.png", href: "/client/otel/rust" },
      { name: "Ruby", sub: "Rails, Sinatra, Rack", icon: "/ruby.png", href: "/client/otel/ruby" },
      { name: "Elixir / Erlang", sub: "Phoenix, Plug", icon: "/elixir.png", href: "/client/otel/elixir" },
      { name: "C++", sub: "The OpenTelemetry C++ SDK", icon: "/cpp.png", href: "/client/otel/cpp" },
    ],
  },
  {
    title: "Servers and clusters",
    items: [
      { name: "OTel Agent", sub: "CPU, memory, disk and network of a server", glyph: "server", href: "/client/otel/host-agent" },
      { name: "Kubernetes", sub: "Nodes, pods, container logs and events", glyph: "cluster", href: "/client/otel/kubernetes" },
    ],
  },
];

function Glyph({ name }) {
  return (
    <svg
      className="otel-lang-icon otel-lang-glyph"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.8"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden
    >
      {name === "server" ? (
        <>
          <rect width="20" height="8" x="2" y="2" rx="2" />
          <rect width="20" height="8" x="2" y="14" rx="2" />
          <path d="M6 6h.01M6 18h.01" />
        </>
      ) : (
        <>
          <path d="m12 2 8.66 5v10L12 22l-8.66-5V7z" />
          <circle cx="12" cy="12" r="3" />
        </>
      )}
    </svg>
  );
}

export default function OtelLanguages() {
  return (
    <div className="otel-langs">
      {GROUPS.map((group) => (
        <div key={group.title} className="otel-langs-group">
          <div className="otel-langs-title">{group.title}</div>
          <div className="otel-langs-grid">
            {group.items.map((item) => (
              <Link key={item.href} href={item.href} className="otel-lang">
                {item.icon ? (
                  <img
                    className="otel-lang-icon"
                    src={item.icon}
                    alt=""
                    width={24}
                    height={24}
                    decoding="async"
                  />
                ) : (
                  <Glyph name={item.glyph} />
                )}
                <span className="otel-lang-text">
                  <span className="otel-lang-name">{item.name}</span>
                  <span className="otel-lang-sub">{item.sub}</span>
                </span>
              </Link>
            ))}
          </div>
        </div>
      ))}
    </div>
  );
}
