import { useId, type KeyboardEvent, type ReactNode } from "react";
import "../traces-vs-spans/traces-vs-spans.css";

type Props<T extends string> = {
  label: string;
  tabs: readonly T[];
  selected: T;
  onSelect: (tab: T) => void;
  badge?: ReactNode;
  children: ReactNode | ((tab: T, index: number) => ReactNode);
};

export function TabbedCard<T extends string>({
  label, tabs, selected, onSelect, badge, children,
}: Props<T>) {
  const id = useId();

  function navigate(event: KeyboardEvent<HTMLButtonElement>, index: number) {
    let next;
    switch (event.key) {
      case "ArrowRight":
        next = (index + 1) % tabs.length;
        break;
      case "ArrowLeft":
        next = (index + tabs.length - 1) % tabs.length;
        break;
      case "Home":
        next = 0;
        break;
      case "End":
        next = tabs.length - 1;
        break;
      default:
        return;
    }
    event.preventDefault();
    onSelect(tabs[next]);
    document.getElementById(`${id}-tab-${next}`)?.focus();
  }

  return (
    <div className="tw-card">
      <div className="tw-tabs" role="tablist" aria-label={label}>
        {badge}
        {tabs.map((tab, i) => (
          <button
            key={tab}
            id={`${id}-tab-${i}`}
            type="button"
            role="tab"
            aria-selected={tab === selected}
            aria-controls={`${id}-panel-${i}`}
            tabIndex={tab === selected ? 0 : -1}
            onClick={() => onSelect(tab)}
            onKeyDown={(event) => navigate(event, i)}
          >
            {tab}
          </button>
        ))}
      </div>
      {tabs.map((tab, i) => (
        <div
          key={tab}
          id={`${id}-panel-${i}`}
          role="tabpanel"
          aria-labelledby={`${id}-tab-${i}`}
          hidden={tab !== selected}
        >
          {typeof children === "function" ? children(tab, i) : tab === selected && children}
        </div>
      ))}
    </div>
  );
}
