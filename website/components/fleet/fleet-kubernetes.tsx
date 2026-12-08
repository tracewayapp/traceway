import { fleetSection } from "@/components/fleet/fleet-content";
import { FleetSectionRow, FleetTerminal } from "@/components/fleet/fleet-parts";

export function FleetKubernetes() {
  return (
    <FleetSectionRow
      section={fleetSection("kubernetes")}
      media={
        <div className="feat-visual flex items-center justify-center p-4 sm:p-10 md:min-h-[340px] md:p-14">
          <FleetTerminal className="w-full max-w-[640px]" />
        </div>
      }
    />
  );
}
