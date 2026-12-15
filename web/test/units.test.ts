import { describe, expect, it } from "vitest";
import { decodeConfig, NotText } from "../src/lib/configText";
import { attentionItems, quietFor, tabMarks } from "../src/lib/attention";
import { deviceSaveCounts, matrixColumns, presence } from "../src/lib/deviceStates";
import { deviceStatus } from "../src/lib/deviceStatus";
import { deck } from "./fixtures/devices";
import { dev, game, home, noHead, ODIN, THOR, waiting } from "./fixtures/home";

const buf = (bytes: number[]) => new Uint8Array(bytes).buffer;

describe("decodeConfig (strict UTF-8)", () => {
  it("decodes UTF-8 and keeps the BOM and CRLF facts", () => {
    const t = decodeConfig(buf([0xef, 0xbb, 0xbf, 0x61, 0x0d, 0x0a, 0x62]));
    expect(t).toEqual({ text: "a\nb", bom: true, crlf: true });
  });
  it("refuses bytes that are not valid UTF-8 instead of replacing them", () => {
    expect(() => decodeConfig(buf([0x61, 0xff, 0xfe, 0x62]))).toThrow(NotText);
    expect(() => decodeConfig(buf([0xc3]))).toThrow(/can't be edited in the browser/);
  });
});

describe("presence", () => {
  it("one column per device, by name, repeated names numbered", () => {
    const a = game({ emulatorId: "eden", gameKey: "a", devices: [dev(THOR, "Newest"), dev(ODIN, "HasIt")] });
    const b = game({ emulatorId: "eden", gameKey: "b", devices: [{ deviceId: "d-two", deviceName: "Thor", state: "HasIt" }] });
    expect(matrixColumns([a, b])).toEqual([
      { id: ODIN, name: "Odin 3" },
      { id: THOR, name: "Thor" },
      { id: "d-two", name: "Thor (2)" },
    ]);
  });
  it("reads HasIt on a game with no save as installed, not as the newest", () => {
    expect(presence(noHead, ODIN)).toBe("empty");
    expect(presence(waiting, THOR)).toBe("waiting");
    expect(presence(waiting, "nobody")).toBe("absent");
  });
  it("counts a device's current saves among the games it has installed", () => {
    expect(deviceSaveCounts([waiting, noHead], ODIN)).toEqual({ current: 1, total: 1, newestHere: 1 });
    expect(deviceSaveCounts([waiting, noHead], THOR)).toEqual({ current: 0, total: 1, newestHere: 0 });
  });
});

describe("attention", () => {
  const now = Date.parse("2026-11-20T12:00:00Z");
  it("says how long a device has been quiet", () => {
    expect(quietFor(new Date(now - 3 * 86_400_000 - 5).toISOString(), now)).toBe("3 days");
    expect(quietFor(new Date(now - 30 * 3_600_000).toISOString(), now)).toBe("30 hours");
    expect(quietFor(null, now)).toBe("");
  });
  it("marks nothing when nothing stands", () => {
    expect(tabMarks(attentionItems(home(0, { openConflicts: 0 }), [], [], now))).toEqual({});
  });
  it("marks the tab where each item gets dealt with", () => {
    const h = home(1, { openConflicts: 0, shizukuOffDevices: [THOR], silentDevices: [ODIN], failedDeliveries24h: 2, diskLow: true, backupNotConfigured: true, configConflicts: 1 });
    const marks = tabMarks(attentionItems(h, [waiting], [], now));
    expect(marks["/devices"]).toEqual({ tone: "fault", count: 2 });
    expect(marks["/games"]).toEqual({ tone: "fault", count: 2 });
    expect(marks["/configs"]).toEqual({ tone: "fault", count: 1 });
    expect(marks["/activity"]).toEqual({ tone: "fault", count: 1 });
    expect(marks["/settings"]).toEqual({ tone: "fault", count: 2 });
    expect(marks["/"]).toBeUndefined();
  });
  it("colours a tab's mark by its most urgent item", () => {
    expect(tabMarks(attentionItems(home(0, { openConflicts: 0 }), [waiting], [], now))["/games"]).toEqual({ tone: "wait", count: 1 });
    expect(tabMarks(attentionItems(home(0, { openConflicts: 0, backupNotConfigured: true }), [], [], now))["/settings"]).toEqual({ tone: "quiet", count: 1 });
    expect(tabMarks(attentionItems(home(0, { openConflicts: 0, silentDevices: [THOR] }), [], [], now))["/devices"]).toEqual({ tone: "ink", count: 1 });
  });
  it("says when the stored files folder is missing and links to Storage", () => {
    const items = attentionItems(home(0, { openConflicts: 0, filesMissing: true }), [], [], now);
    expect(items[0]).toEqual({
      tab: "/settings", key: "files-missing", tone: "fault",
      text: "The stored files folder is missing. Nothing is stored until it is back.",
      href: "/settings?s=storage", action: "See storage",
    });
    expect(attentionItems(home(0, { openConflicts: 0 }), [], [], now).some((i) => i.key === "files-missing")).toBe(false);
  });
  it("names the missing stored files folder when the server says which", () => {
    const items = attentionItems(home(0, { openConflicts: 0, filesMissing: true, filesMissingPath: "/mnt/nas/tandem" }), [], [], now);
    expect(items[0]).toMatchObject({
      key: "files-missing", tone: "fault",
      text: "The stored files folder /mnt/nas/tandem is missing. Nothing is stored until it is back.",
    });
  });
  it("names failed deliveries and links to Activity", () => {
    const items = attentionItems(home(0, { openConflicts: 0, failedDeliveries24h: 3 }), [], [], now);
    expect(items[0]).toMatchObject({ text: "3 deliveries failed in the last day.", href: "/activity", tone: "fault" });
  });
});

describe("linux devices", () => {
  const now = Date.parse("2026-11-20T12:00:00Z");
  it("linux device never shows Shizuku off", () => {
    expect(deviceStatus(deck, now).text).toBe("online");
    const h = home(1, { openConflicts: 0, shizukuOffDevices: [deck.id] });
    h.devices = [deck];
    expect(attentionItems(h, [], [], now).filter((i) => i.key.startsWith("shizuku"))).toEqual([]);
  });
});
