import { fleetSection } from "@/components/fleet/fleet-content";
import { CROP, CROP_ALT, FLEET_IMG, FleetSectionRow, Shot } from "@/components/fleet/fleet-parts";

export function FleetClickThrough() {
  return (
    <FleetSectionRow
      section={fleetSection("click-through")}
      className="pt-12 pb-24 md:pt-14 md:pb-28"
      media={<Shot img={FLEET_IMG.issues} box={CROP.issuesWide} alt={CROP_ALT.issuesWide} />}
    />
  );
}
