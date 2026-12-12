// Page of the layout editor in openHAB: sign-in, list of the displays, the editor
// (wb-display-editor.js) for one of them.
//
// Sign-in: the OAuth flow of openHAB itself (the login page /auth, as the Main UI uses it), the
// access token stays in memory, the refresh token in the session storage of this tab. No session
// cookie is requested, so the session of the Main UI stays as it is. Instead an API token of an
// administrator (profile page of the Main UI) can be entered.
//
// The REST API (/rest/wbsmarthome/...) is for administrators only.

const BASE = location.pathname.replace(/[^/]*$/, ""); // .../wbsmarthome/display-editor/
const REDIRECT_URI = location.origin + BASE;
const CLIENT_ID = REDIRECT_URI;
const KEY = "wbsmarthome.editor:";
const store = {
  get: (k) => sessionStorage.getItem(KEY + k) ?? localStorage.getItem(KEY + k),
  set: (k, v, remember) => (remember ? localStorage : sessionStorage).setItem(KEY + k, v),
  del: (k) => { sessionStorage.removeItem(KEY + k); localStorage.removeItem(KEY + k); },
};

const LANG = (navigator.language || "en").startsWith("de") ? "de" : "en";
const TEXTS = {
  en: {
    title: "Display layout", login: "Sign in with openHAB", logout: "Sign out",
    login_hint: "Editing the layout of a display needs an administrator of openHAB.",
    token: "or an API token", token_save: "Use", remember: "remember in this browser",
    displays: "Displays", none: "No display found. Displays appear here once they are online in openHAB.",
    edit: "Edit layout", offline: "offline", forbidden: "This user is not an administrator.", error: "Error: ",
  },
  de: {
    title: "Display-Layout", login: "Mit openHAB anmelden", logout: "Abmelden",
    login_hint: "Das Layout eines Displays kann nur ein Administrator von openHAB ändern.",
    token: "oder ein API-Token", token_save: "Verwenden", remember: "in diesem Browser merken",
    displays: "Displays", none: "Kein Display gefunden. Displays erscheinen hier, sobald sie in openHAB online sind.",
    edit: "Layout bearbeiten", offline: "offline", forbidden: "Dieser Benutzer ist kein Administrator.", error: "Fehler: ",
  },
};
const t = (key) => TEXTS[LANG][key] ?? TEXTS.en[key] ?? key;

function esc(value) {
  return String(value ?? "").replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" })[c]);
}

function random(bytes = 32) {
  const a = new Uint8Array(bytes);
  crypto.getRandomValues(a);
  return b64url(a);
}

function b64url(bytes) {
  return btoa(String.fromCharCode(...new Uint8Array(bytes))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

class HttpError extends Error {
  constructor(status, body) {
    super(body?.message || body?.error?.message || `HTTP ${status}`);
    this.status = status;
    this.code = body?.code;
  }
}

// ---- Tokens ------------------------------------------------------------------------------------
let accessToken = null;

async function tokenRequest(params) {
  const response = await fetch("/rest/auth/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams(params),
    credentials: "omit", // no session cookie: the one of the Main UI stays
  });
  const body = await response.json().catch(() => ({}));
  if (!response.ok) throw new HttpError(response.status, { message: body.error_description || body.error });
  accessToken = body.access_token;
  if (body.refresh_token) store.set("refresh", body.refresh_token, false);
  return body;
}

async function refresh() {
  const token = store.get("refresh");
  if (!token) return false;
  try {
    await tokenRequest({ grant_type: "refresh_token", client_id: CLIENT_ID, refresh_token: token });
    return true;
  } catch (_err) {
    store.del("refresh");
    return false;
  }
}

async function login() {
  const state = random(16);
  const verifier = random(32);
  sessionStorage.setItem(KEY + "state", state);
  const params = { response_type: "code", client_id: CLIENT_ID, redirect_uri: REDIRECT_URI, scope: "admin", state };
  if (crypto.subtle) { // only in a secure context (https, localhost)
    sessionStorage.setItem(KEY + "verifier", verifier);
    const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier));
    Object.assign(params, { code_challenge: b64url(digest), code_challenge_method: "S256" });
  } else {
    sessionStorage.removeItem(KEY + "verifier");
  }
  location.assign("/auth?" + new URLSearchParams(params));
}

// Back from /auth with ?code=...&state=...
async function finishLogin() {
  const query = new URLSearchParams(location.search);
  const code = query.get("code");
  if (!code) return;
  history.replaceState(null, "", BASE); // the code is used once, keep it out of the history
  const state = sessionStorage.getItem(KEY + "state");
  const verifier = sessionStorage.getItem(KEY + "verifier");
  sessionStorage.removeItem(KEY + "state");
  sessionStorage.removeItem(KEY + "verifier");
  if (!state || query.get("state") !== state) throw new Error("Sign-in was not started on this page");
  const params = { grant_type: "authorization_code", code, redirect_uri: REDIRECT_URI, client_id: CLIENT_ID };
  if (verifier) params.code_verifier = verifier;
  await tokenRequest(params);
}

function logout() {
  const token = store.get("refresh");
  if (token && accessToken) {
    fetch("/rest/auth/logout", { method: "POST", credentials: "omit",
      headers: { "Content-Type": "application/x-www-form-urlencoded", Authorization: "Bearer " + accessToken },
      body: new URLSearchParams({ refresh_token: token }) }).catch(() => {});
  }
  accessToken = null;
  store.del("refresh");
  store.del("apitoken");
  showLogin();
}

// ---- REST --------------------------------------------------------------------------------------
async function rest(method, path, body, retry = true) {
  const token = store.get("apitoken") || accessToken;
  const headers = { Accept: "application/json" };
  if (token) headers.Authorization = "Bearer " + token;
  if (body !== undefined) headers["Content-Type"] = "application/json";
  const response = await fetch("/rest/" + path, { method, headers, credentials: "omit",
    body: body !== undefined ? JSON.stringify(body) : undefined });
  if (response.status === 401 && retry && !store.get("apitoken") && await refresh()) {
    return rest(method, path, body, false);
  }
  const data = await response.json().catch(() => ({}));
  if (!response.ok) throw new HttpError(response.status, data);
  return data;
}

// ---- Views -------------------------------------------------------------------------------------
const app = document.getElementById("app");

function bar(extra = "") {
  return `<div class="bar">WB Smarthome · ${esc(t("title"))}<span class="spacer"></span>${extra}</div>`;
}

function showLogin(error = "") {
  app.innerHTML = `${bar()}<div class="page"><div class="card">
      <p>${esc(t("login_hint"))}</p>
      ${error ? `<div class="error">${esc(error)}</div>` : ""}
      <button class="primary" id="login">${esc(t("login"))}</button>
      <form class="token" id="token-form">
        <span class="hint">${esc(t("token"))}</span>
        <input type="password" id="token" autocomplete="off" placeholder="oh.…">
        <label class="hint"><input type="checkbox" id="remember"> ${esc(t("remember"))}</label>
        <button type="submit">${esc(t("token_save"))}</button>
      </form></div></div>`;
  document.getElementById("login").onclick = () => login().catch((err) => showLogin(err.message));
  document.getElementById("token-form").onsubmit = (e) => {
    e.preventDefault();
    const token = document.getElementById("token").value.trim();
    if (!token) return;
    store.set("apitoken", token, document.getElementById("remember").checked);
    showDisplays();
  };
}

async function showDisplays() {
  let displays;
  try {
    displays = (await rest("GET", "wbsmarthome/displays")).displays;
  } catch (err) {
    return failed(err);
  }
  app.innerHTML = `${bar(`<button id="logout">${esc(t("logout"))}</button>`)}<div class="page"><div class="card">
      <h3>${esc(t("displays"))}</h3>
      ${displays.length ? `<ul class="displays">${displays.map((d) => `<li>
          <div class="name">${esc(d.label)}<div class="uid">${esc(d.uid)}</div></div>
          ${d.online ? "" : `<span class="offline">${esc(t("offline"))}</span>`}
          <button data-uid="${esc(d.uid)}" data-label="${esc(d.label)}">${esc(t("edit"))}</button></li>`).join("")}</ul>`
        : `<p class="hint">${esc(t("none"))}</p>`}
    </div></div>`;
  document.getElementById("logout").onclick = logout;
  app.querySelectorAll("button[data-uid]").forEach((b) => (b.onclick = () => {
    history.pushState({ uid: b.dataset.uid }, "", `${BASE}#${encodeURIComponent(b.dataset.uid)}`);
    showEditor(b.dataset.uid, b.dataset.label);
  }));
}

async function showEditor(uid, label) {
  let items = [];
  try {
    items = await rest("GET", "items?fields=name,label,type,category&staticDataOnly=true");
  } catch (err) {
    if (err.status === 401 || err.status === 403) return failed(err);
    // without the item list: names can still be typed
  }
  const editor = document.createElement("wb-display-editor");
  const path = "wbsmarthome/displays/" + encodeURIComponent(uid);
  editor.api = {
    get: () => rest("GET", path),
    save: (layout, version) => rest("PUT", path, { layout, version }),
  };
  editor.items = items.map((i) => ({ name: i.name, label: i.label, type: i.type }));
  editor.language = LANG;
  editor.name = label || uid;
  editor.addEventListener("close", () => {
    if (history.state?.uid) {
      history.back(); // popstate shows the list
    } else { // opened with the link of a display
      history.replaceState(null, "", BASE);
      showDisplays();
    }
  });
  app.replaceChildren(editor);
}

function failed(err) {
  if (err.status === 401) {
    accessToken = null;
    store.del("apitoken");
    return showLogin();
  }
  if (err.status === 403) return showLogin(t("forbidden"));
  app.innerHTML = `${bar()}<div class="page"><div class="error">${esc(t("error") + err.message)}</div></div>`;
}

function route() {
  const uid = decodeURIComponent(location.hash.slice(1));
  return uid ? showEditor(uid, uid) : showDisplays();
}

window.addEventListener("popstate", route);

(async () => {
  try {
    await finishLogin();
  } catch (err) {
    return showLogin(err.message);
  }
  if (!accessToken && !store.get("apitoken")) await refresh();
  route();
})();
