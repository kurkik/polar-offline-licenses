// Offline-key page. Its wording, products and portal link come from GET /v1/info (licensing.config.json).
// Stores nothing: no localStorage, no cookies, and the license key never goes into a URL.
"use strict";

let INFO = { page: { file_name: "offline-key.txt" }, products: {}, offline_prefixes: [], portal_url: null };

const BASIS = {
  renewing: "Renews automatically",
  period_end: "Ends at the end of the paid period",
  trial: "Trial",
  past_due: "Payment overdue: update your payment method in the portal to keep using it",
  manual: "Granted",
};


const $ = (id) => document.getElementById(id);
let currentToken = "";

function show(el, visible) {
  el.hidden = !visible;
}

function message(text, kind) {
  const el = $("message");
  el.textContent = text;
  el.className = `message ${kind || "error"}`;
  show(el, Boolean(text));
}

function setPortal(url) {
  for (const a of document.querySelectorAll("a.portal-link")) a.href = url;
  for (const el of document.querySelectorAll(".needs-portal")) show(el, Boolean(url));
}

function decodePayload(token) {
  const part = token.split(".")[1];
  const b64 = part.replace(/-/g, "+").replace(/_/g, "/");
  const bin = atob(b64 + "=".repeat((4 - (b64.length % 4)) % 4));
  const bytes = Uint8Array.from(bin, (c) => c.charCodeAt(0));
  return JSON.parse(new TextDecoder().decode(bytes));
}

function formatDate(unix) {
  return new Date(unix * 1000).toLocaleString(undefined, { dateStyle: "long", timeStyle: "short" });
}

function shellQuote(s) {
  return `'${s.replace(/'/g, `'\\''`)}'`;
}

function usageItem(label, code) {
  const li = document.createElement("li");
  const p = document.createElement("p");
  p.textContent = label;
  const row = document.createElement("div");
  row.className = "code-row";
  const pre = document.createElement("code");
  pre.textContent = code;
  const button = document.createElement("button");
  button.type = "button";
  button.className = "secondary small";
  button.textContent = "Copy";
  button.addEventListener("click", () => copy(code, button));
  row.append(pre, button);
  li.append(p, row);
  return li;
}

async function copy(text, button) {
  try {
    await navigator.clipboard.writeText(text);
    const was = button.textContent;
    button.textContent = "Copied";
    setTimeout(() => (button.textContent = was), 1500);
  } catch {
    message("Couldn't copy: select the text and copy it yourself.");
  }
}

function render(token) {
  const p = decodePayload(token);
  currentToken = token;

  const holder = [p.holder?.name, p.holder?.email_masked && `(${p.holder.email_masked})`].filter(Boolean).join(" ");
  $("holder").textContent = holder || "—";
  const codes = p.products || [];
  $("products").textContent = codes.map((c) => INFO.products[c]?.name || c).join(", ");
  $("basis").textContent = BASIS[p.basis] || p.basis;
  $("valid-until").textContent = formatDate(p.exp);
  $("renew-before").textContent = formatDate(p.exp);
  $("token").value = token;

  const page = INFO.page;
  const commands = [...new Set(codes.flatMap((c) => INFO.products[c]?.set_commands || []))];
  const usage = $("usage");
  usage.replaceChildren();
  if (page.lease_env) {
    const reader = page.env_reader ? `, read by ${page.env_reader}` : "";
    usage.append(usageItem(`Environment variable (CI, containers)${reader}:`, `export ${page.lease_env}=${shellQuote(token)}`));
  }
  if (page.lease_file_env) {
    usage.append(usageItem("A file: download it, then point to it:", `export ${page.lease_file_env}="$HOME/${page.file_name}"`));
  }
  for (const command of commands) {
    usage.append(usageItem(`Store it with ${command.split(" ")[0]}:`, `${command} ${shellQuote(token)}`));
  }
  show($("usage-section"), usage.childElementCount > 0);

  show($("result"), true);
  $("result").scrollIntoView({ behavior: "smooth", block: "start" });
}

async function issue(event) {
  event.preventDefault();
  message("");
  show($("result"), false);
  const key = $("key").value.trim();
  if (!key) return;
  const prefixes = INFO.offline_prefixes || [];
  if (prefixes.length && !prefixes.some((p) => key.startsWith(`${p}-`))) {
    message(`Offline keys are issued for license keys starting with ${prefixes.join(", ")}. Copy the key again from your email or portal.`);
    return;
  }

  const button = $("issue");
  button.disabled = true;
  button.textContent = "Issuing…";
  try {
    const res = await fetch("/v1/lease", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ key, offline: true }),
      cache: "no-store",
      referrerPolicy: "no-referrer",
    });
    const body = await res.json().catch(() => ({}));
    if (res.status === 200 && body.lease) {
      render(body.lease);
    } else if (res.status === 400 && body.error === "unknown_prefix") {
      message("Offline keys aren't issued for this license key. Copy it again from your email or portal.");
    } else if (res.status === 400) {
      message("That doesn't look like a license key. Copy it again from your email or portal.");
    } else if (res.status === 403) {
      message("This key has no active subscription. Renew it in your polar.sh portal, or buy a new one.");
    } else if (res.status === 429) {
      message("Too many tries. Wait a minute and try again.");
    } else {
      message("Couldn't reach polar.sh just now. Try again in a minute.");
    }
  } catch {
    message("No connection to the license server. Check your network and try again.");
  } finally {
    button.disabled = false;
    button.textContent = "Issue";
  }
}

function download() {
  if (!currentToken) return;
  const url = URL.createObjectURL(new Blob([currentToken + "\n"], { type: "text/plain" }));
  const a = document.createElement("a");
  a.href = url;
  a.download = INFO.page.file_name;
  document.body.append(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

async function loadInfo() {
  try {
    const res = await fetch("/v1/info");
    if (!res.ok) throw new Error(String(res.status));
    INFO = await res.json();
  } catch {
    message("Couldn't load this page's settings. Reload the page in a minute.");
    return;
  }
  const page = INFO.page || {};
  if (page.title) {
    document.title = page.title;
    $("title").textContent = page.title;
  }
  if (page.lede) $("lede").textContent = page.lede;
  if (page.welcome) $("welcome-text").textContent = page.welcome;
  if (page.key_placeholder) $("key").placeholder = page.key_placeholder;
  setPortal(INFO.portal_url);
  if (page.source_url) {
    $("source-link").href = page.source_url;
    show($("source"), true);
  }
  if (page.terms_url) {
    $("terms-link").href = page.terms_url;
    show($("terms-link"), true);
  }
  if (page.privacy_url) {
    for (const a of document.querySelectorAll("a.privacy-link")) a.href = page.privacy_url;
    show($("privacy-link"), true);
    show($("privacy-note"), true);
  }
  show($("legal"), Boolean(page.terms_url || page.privacy_url));
  if (page.operator) $("operator-name").textContent = page.operator;
  if (page.contact_email) {
    $("contact-link").href = `mailto:${page.contact_email}`;
    $("contact-link").textContent = page.contact_email;
    show($("contact-link"), true);
  }
  show($("operator"), Boolean(page.operator || page.contact_email));
  if (INFO.env && INFO.env !== "production") {
    $("env-badge").textContent = INFO.env;
    show($("env-badge"), true);
  }
}

document.addEventListener("DOMContentLoaded", () => {
  const params = new URLSearchParams(location.search);
  if (params.has("welcome")) show($("welcome"), true);
  if (location.search) history.replaceState(null, "", location.pathname);

  $("issue-form").addEventListener("submit", issue);
  $("copy-token").addEventListener("click", (e) => copy(currentToken, e.currentTarget));
  $("download-token").addEventListener("click", download);
  loadInfo();
});
