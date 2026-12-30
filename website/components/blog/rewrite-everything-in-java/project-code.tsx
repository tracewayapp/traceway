"use client";

import { Children, isValidElement, useState, type ReactNode } from "react";
import { ArrowUpRight } from "lucide-react";
import { TabbedCard } from "./tabbed-card";
import "./project-code.css";

const layers = ["Controller", "Model", "Repository"] as const;
const sources = {
  Java: {
    root: "c106cf6e1e96a5903d60844c1354cc1d36f1b009/backend-java/src/main/java/com/tracewayapp/traceway",
    Controller: "controllers/ProjectController.java#L34-L48",
    Model: "models/projects/Project.java#L15-L18",
    Repository: "repositories/transactional/ProjectRepository.java#L60-L71",
  },
  Rust: {
    root: "fc85715e9a51b12c1d58a2489aebaa29480af88b/backend-rust/src",
    Controller: "controllers/projects.rs#L57-L67",
    Model: "models/project.rs#L85-L103",
    Repository: "repositories/transactional/projects.rs#L172-L194",
  },
};

export function ProjectCode({ language, children }: { language: keyof typeof sources; children: ReactNode }) {
  const [active, setActive] = useState<(typeof layers)[number]>(layers[0]);
  const snippets = Children.toArray(children).filter(isValidElement);
  const source = sources[language];
  if (snippets.length !== layers.length) {
    throw new Error(`Expected one ${language} snippet for each of ${layers.join(", ")}`);
  }

  return (
    <div className="tw-explorer project-code" data-language={language}>
      <TabbedCard
        label={`${language} project list`}
        tabs={layers}
        selected={active}
        onSelect={setActive}
        badge={<span className="project-language" aria-hidden="true">{language}</span>}
      >
        {(layer, i) => (
          <>
            {snippets[i]}
            <a
              href={`https://github.com/tracewayapp/traceway/blob/${source.root}/${source[layer]}`}
              aria-label={`View the ${language} ${layer.toLowerCase()} on GitHub`}
            >
              {source[layer].split("#")[0].split("/").pop()}
              <ArrowUpRight aria-hidden="true" size={14} />
            </a>
          </>
        )}
      </TabbedCard>
    </div>
  );
}
