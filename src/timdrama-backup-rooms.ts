// Pure Android SavedRoom <-> desktop RoomEntry conversion for the
// Tim Drama backup. Token preservation is the contract: importing
// a backup on a second device must reuse the exact same member /
// owner tokens, never mint or rotate new ones, so phone and PC
// can be signed in to the same room at the same time.

export interface DesktopRoomEntry {
  room: string;
  token: string;
  name: string;
  title: string;
  mode: string;
  role: string;
  closed: boolean;
  links: Record<string, string>;
}

export interface AndroidSavedRoom {
  slug: string;
  title: string;
  myName: string;
  myToken: string;
  myRole: string;
  mode: string;
  closed: boolean;
  url: string;
  anon: string;
  draft: string;
  lastOpenedMs: number;
  memberTokens: Record<string, string>;
}

const str = (v: unknown): string => (typeof v === "string" ? v : "");

export function inviteLinkFor(
  slug: string, name: string, token: string, url: string, anon: string,
): string {
  return `musedeck://room?room=${encodeURIComponent(slug)}` +
    `&name=${encodeURIComponent(name)}` +
    `&token=${encodeURIComponent(token)}` +
    `&url=${encodeURIComponent(url)}` +
    `&anon=${encodeURIComponent(anon)}&mode=both`;
}

export function tokenFromInviteLink(link: unknown): string {
  try {
    return new URL(String(link)).searchParams.get("token") || "";
  } catch {
    return "";
  }
}

/** Android SavedRoom[] -> desktop RoomEntry[] (import on PC). */
export function androidRoomsToDesktop(
  saved: unknown, url: string, anon: string,
): DesktopRoomEntry[] {
  if (!Array.isArray(saved)) return [];
  const rooms: DesktopRoomEntry[] = [];
  for (const raw of saved) {
    const r = (raw ?? {}) as Record<string, unknown>;
    const slug = str(r.slug);
    if (!slug) continue;
    const links: Record<string, string> = {};
    const tokens = (r.memberTokens ?? {}) as Record<string, unknown>;
    for (const [name, token] of Object.entries(tokens)) {
      if (typeof token === "string" && token) {
        links[name] = inviteLinkFor(slug, name, token, url, anon);
      }
    }
    rooms.push({
      room: slug,
      token: str(r.myToken),
      name: str(r.myName),
      title: str(r.title),
      mode: str(r.mode) || "parallel",
      role: str(r.myRole),
      closed: r.closed === true,
      links,
    });
  }
  return rooms;
}

/** Desktop RoomEntry[] -> Android SavedRoom[] (export to phone). */
export function desktopRoomsToAndroid(
  rooms: unknown,
): AndroidSavedRoom[] {
  if (!Array.isArray(rooms)) return [];
  const saved: AndroidSavedRoom[] = [];
  for (const raw of rooms) {
    const e = (raw ?? {}) as Record<string, unknown>;
    const slug = str(e.room);
    if (!slug) continue;
    const memberTokens: Record<string, string> = {};
    const links = (e.links ?? {}) as Record<string, unknown>;
    for (const [name, link] of Object.entries(links)) {
      const token = tokenFromInviteLink(link);
      if (token) memberTokens[name] = token;
    }
    // The owner's own token must survive even when no self invite
    // link was ever stored: Android keys memberTokens by member
    // name and myToken separately, so seed the self entry too.
    const myName = str(e.name);
    const myToken = str(e.token);
    if (myName && myToken) {
      memberTokens[myName] = myToken;
    }
    saved.push({
      slug,
      title: str(e.title),
      myName,
      myToken,
      myRole: str(e.role),
      mode: str(e.mode) || "parallel",
      closed: e.closed === true,
      url: "",
      anon: "",
      draft: "",
      lastOpenedMs: 0,
      memberTokens,
    });
  }
  return saved;
}
