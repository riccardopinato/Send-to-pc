// An authenticated, short-lived, relay-only ICE configuration for a WAN
// session. Never store TURN credentials in localStorage or the QR image.
export async function fetchRemoteIce(session, base = location.origin) {
  if (!session || !/^[A-Za-z0-9_-]{32}$/.test(session.id) ||
      !/^[A-Za-z0-9_-]{43}$/.test(session.browserToken)) {
    throw new Error("invalid_remote_session");
  }
  const url = new URL("/api/remote/" + session.id + "/ice", base);
  if (url.protocol !== "https:") throw new Error("wan_requires_https");
  const response = await fetch(url, {
    method: "GET", cache: "no-store",
    headers: { Authorization: "Bearer " + session.browserToken }
  });
  if (!response.ok) throw new Error("turn_unavailable_" + response.status);
  const x = await response.json();
  if (!Array.isArray(x.urls) || x.urls.length < 1 || x.urls.length > 3 ||
      x.urls.some(u => typeof u !== "string" ||
        !/^turns?:[a-zA-Z0-9][a-zA-Z0-9.:-]*(?:\?transport=(?:tcp|udp))?$/.test(u)) ||
      typeof x.username !== "string" || x.username.length > 120 ||
      typeof x.credential !== "string" || x.credential.length > 128 ||
      x.iceTransportPolicy !== "relay" ||
      !Number.isSafeInteger(x.expiresAt) || x.expiresAt <= Date.now()) {
    throw new Error("invalid_turn_configuration");
  }
  return {
    iceServers: [{ urls: x.urls, username: x.username, credential: x.credential }],
    iceTransportPolicy: "relay"
  };
}
