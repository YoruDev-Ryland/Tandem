/** What a device's platform is called on screen. */
export function platformLabel(p: string): string {
  switch (p.toLowerCase()) {
    case "android": return "Android";
    case "linux": return "Linux PC";
    default: return p ? p[0]!.toUpperCase() + p.slice(1) : "";
  }
}

/** Linux PCs sync saves only for now: no config groups, no vault, no Shizuku. */
export const syncsConfigs = (p: string) => p.toLowerCase() !== "linux";
