import { fleetSection } from "@/components/fleet/fleet-content";
import { CROP, CROP_ALT, FLEET_IMG, FleetSectionRow, Partial } from "@/components/fleet/fleet-parts";

export function FleetSwitcher() {
  return (
    <FleetSectionRow
      section={fleetSection("switcher")}
      media={
        <div className="feat-visual">
          <Partial img={FLEET_IMG.switcher} box={CROP.switcherMenu} alt={CROP_ALT.switcherMenu} max={400} />
        </div>
      }
    />
  );
}
