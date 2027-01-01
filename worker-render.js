/*
 * worker.js, plus a real browser — for the sites that answer a plain fetch
 * with a JS interstitial instead of the page.
 *
 * Use it only if worker.js comes back with x-challenge: 1. A Worker's own
 * fetch() executes no JavaScript and carries no browser fingerprint, so a
 * site behind an interstitial answers it with the interstitial, and no
 * amount of header-setting changes that. Browser Rendering runs actual
 * Chromium on Cloudflare's edge: the page's scripts run, the challenge
 * resolves the way it does in a browser, and what comes back is the
 * rendered DOM.
 *
 * It costs more in every sense — Workers Paid plan, seconds rather than
 * milliseconds, metered per session — so it is opt-in per request with
 * &render=1 and everything else takes the ordinary path.
 *
 * To use this instead of worker.js:
 *   npm i @cloudflare/puppeteer
 *   wrangler.toml:  main = "worker-render.js"
 *                   [browser]
 *                   binding = "BROWSER"
 *
 * &wait=<css selector> returns as soon as that element exists (for these
 * sites, "#list-chapter") rather than after a fixed sleep that is either
 * wasteful or too short.
 */

import puppeteer from "@cloudflare/puppeteer";
import worker from "./worker.js";

const GOTO_TIMEOUT_MS = 45000;
const WAIT_TIMEOUT_MS = 25000;
const USER_AGENT =
  "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
  "Chrome/126.0 Mobile Safari/537.36";

async function renderPage(env, target, waitFor) {
  const browser = await puppeteer.launch(env.BROWSER);
  try {
    const page = await browser.newPage();
    await page.setUserAgent(USER_AGENT);
    const res = await page.goto(target, { waitUntil: "domcontentloaded", timeout: GOTO_TIMEOUT_MS });
    if (waitFor) {
      try {
        await page.waitForSelector(waitFor, { timeout: WAIT_TIMEOUT_MS });
      } catch {
        /* never appeared — hand back what there is, so the caller can see
           WHY rather than getting a failure with nothing to look at */
      }
    }
    return { html: await page.content(), status: res ? res.status() : 0, url: page.url() };
  } finally {
    await browser.close();
  }
}

const say = (status, error) => Response.json({ error }, { status });

export default {
  async fetch(request, env, ctx) {
    /* worker.js answers everything first: its token, its allowlist, its
       redirect checks, and the app's own /app/ routes. Only a page it
       reached, or was challenged for, is worth a browser. */
    const url = new URL(request.url);
    const render = url.searchParams.get("render") === "1";
    const waitFor = url.searchParams.get("wait") || "";
    for (const p of ["render", "wait", ...(render ? ["head", "strip"] : [])]) url.searchParams.delete(p);
    const plain = await worker.fetch(new Request(url, request), env, ctx);
    /* set on a page it reached for a caller with the token, and on nothing
       else: /health and the /app/ routes answer 200 to anyone */
    const reached = plain.headers.get("x-upstream-url");
    if (!render || !reached || (plain.status !== 200 && plain.status !== 409)) return plain;
    if (!env.BROWSER) return say(501, "no BROWSER binding - see the header comment");

    let out;
    try {
      out = await renderPage(env, url.searchParams.get("url"), waitFor);
    } catch (e) {
      return say(502, `render failed: ${e && e.message ? e.message : e}`);
    }
    /* A browser follows redirects itself, so hold it to where worker.js ended
       up, which was checked hop by hop. */
    if (new URL(out.url).host !== new URL(reached).host) {
      return say(403, `the browser was sent elsewhere: ${out.url}`);
    }
    /* "Just a moment" still in the DOM means the challenge did not clear */
    const stuck = out.html.includes("Just a moment") || out.status === 503;
    return new Response(out.html, {
      status: stuck ? 409 : 200,
      headers: {
        "content-type": "text/html; charset=utf-8",
        "x-upstream-status": String(out.status),
        "x-upstream-url": out.url,
        "x-challenge": stuck ? "1" : "0",
        "x-rendered": "1",
      },
    });
  },
};
