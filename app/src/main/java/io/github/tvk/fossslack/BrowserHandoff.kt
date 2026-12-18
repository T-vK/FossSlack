package io.github.tvk.fossslack

import java.net.URI

// Only Slack's launch interstitial is eligible. Never choose a workspace, identity
// provider or consent option, or follow a desktop-app URL outside this WebView.
internal fun isLaunchPage(url: String): Boolean {
    if (!isSlackPage(url)) return false
    val uri = URI(url)
    return uri.host != "app.slack.com" && uri.rawPath.trimEnd('/') == "/ssb/redirect"
}

// Recheck the origin and route inside the document because WebView navigations are
// asynchronous. Use Slack's own browser control so its session handoff stays intact.
internal const val OPEN_WEB_CLIENT = """
(() => {
    if (location.protocol !== "https:" || location.port || location.hostname === "app.slack.com" ||
        !(location.hostname === "slack.com" || location.hostname.endsWith(".slack.com")) ||
        !/^\/ssb\/redirect\/?$/.test(location.pathname) || window.__fossSlackOpened) return false;
    const links = Array.from(document.querySelectorAll("a[href], button")).filter(el => {
        if (el.hidden || el.disabled || el.getAttribute("aria-disabled") === "true" || !el.getClientRects().length) return false;
        const dest = new URL(el.getAttribute("href") || "#", location.href);
        if (dest.username || dest.password) return false;
        if (dest.origin === "https://app.slack.com" && /^\/client\/T[A-Z0-9]+(\/|$)/.test(dest.pathname)) return true;
        if (dest.origin !== location.origin) return false;
        return /^\/messages\/?$/.test(dest.pathname) ||
            el.getAttribute("data-qa") === "open_in_browser" ||
            /^use slack in your browser$/i.test(el.textContent.trim());
    });
    if (links.length !== 1) return false;
    window.__fossSlackOpened = true;
    links[0].click();
    return true;
})()
"""

// Slack may insert its OneTrust banner well after the login form becomes interactive.
// Reject optional cookies only when the page presents an unambiguous refusal control.
internal const val DECLINE_OPTIONAL_COOKIES = """
(() => {
    if (location.protocol !== "https:" || location.port || location.username || location.password ||
        !(location.hostname === "slack.com" || location.hostname.endsWith(".slack.com")) ||
        location.hostname === "app.slack.com" || window.__fossSlackDeclined) return false;
    const choices = Array.from(document.querySelectorAll("button")).filter(el => {
        if (el.hidden || el.disabled || el.form || el.getAttribute("aria-disabled") === "true" ||
            !el.getClientRects().length || getComputedStyle(el).visibility !== "visible") return false;
        return el.id === "onetrust-reject-all-handler" ||
            /^(reject all cookies|reject optional cookies|alle cookies ablehnen|optionale cookies ablehnen)$/i
                .test(el.textContent.trim().replace(/\s+/g, " "));
    });
    if (choices.length !== 1) return false;
    window.__fossSlackDeclined = true;
    choices[0].click();
    return true;
})()
"""
