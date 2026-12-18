import express, {type Request, type Response} from 'express';
import {spawn} from 'node:child_process';
import crypto from 'node:crypto';
import dns from 'node:dns/promises';
import fs from 'node:fs/promises';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import {fileURLToPath} from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

function resolveListenPort(): number {
  const args = process.argv.slice(2);
  for (let i = 0; i < args.length; i++) {
    if (args[i] === '--port' && args[i + 1]) {
      const parsed = Number(args[i + 1]);
      if (Number.isFinite(parsed) && parsed > 0) return parsed;
    } else if (args[i].startsWith('--port=')) {
      const parsed = Number(args[i].slice('--port='.length));
      if (Number.isFinite(parsed) && parsed > 0) return parsed;
    }
  }
  const envPort = Number(process.env.PORT);
  const nginxPort = Number(process.env.NGINX_PORT);
  const defaultAppPort = Number(process.env.DEFAULT_APP_PORT) || 3000;
  if (Number.isFinite(envPort) && envPort > 0) {
    if (Number.isFinite(nginxPort) && nginxPort > 0 && envPort === nginxPort) {
      return defaultAppPort;
    }
    return envPort;
  }
  return defaultAppPort;
}

const PORT = resolveListenPort();
const MAX_REDIRECTS = 5;
const MAX_HTML_BYTES = 2 * 1024 * 1024; // 2 MB cap for HTML parsing
const PROBE_TIMEOUT_MS = 18_000;
const DOWNLOAD_TIMEOUT_MS = 60_000;
const MOBILE_USER_AGENT =
  'Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36';
const DESKTOP_USER_AGENT =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36';

interface VideoOption {
  url: string;
  format: string;
  label: string;
  kind?: 'video' | 'audio';
  resolution?: string;
  sizeBytes?: number;
  audioUrl?: string;
}

interface ProcessResult {
  title: string;
  thumbnail: string | null;
  sourceHost: string;
  options: VideoOption[];
}

function isPrivateIPv4(ip: string): boolean {
  const parts = ip.split('.').map(Number);
  if (parts.length !== 4 || parts.some((n) => Number.isNaN(n) || n < 0 || n > 255)) {
    return true;
  }
  const [a, b] = parts;
  if (a === 0 || a === 10 || a === 127) return true;
  if (a === 100 && b >= 64 && b <= 127) return true; // CGNAT
  if (a === 169 && b === 254) return true; // link-local / cloud metadata
  if (a === 172 && b >= 16 && b <= 31) return true; // private
  if (a === 192 && b === 168) return true; // private
  if (a >= 224) return true; // multicast & reserved
  return false;
}

function isPrivateIPv6(ip: string): boolean {
  const normalized = ip.toLowerCase().split('%')[0];
  if (normalized === '::' || normalized === '::1') return true;
  if (normalized.startsWith('fc') || normalized.startsWith('fd')) return true; // ULA
  if (
    normalized.startsWith('fe8') ||
    normalized.startsWith('fe9') ||
    normalized.startsWith('fea') ||
    normalized.startsWith('feb')
  ) {
    return true; // link-local
  }
  if (normalized.startsWith('ff')) return true; // multicast
  if (normalized.startsWith('::ffff:')) {
    const mapped = normalized.slice(7);
    if (net.isIPv4(mapped)) {
      return isPrivateIPv4(mapped);
    }
    return true;
  }
  return false;
}

function isBlockedHostname(hostname: string): boolean {
  const lower = hostname.toLowerCase().replace(/\.$/, '');
  if (!lower) return true;
  if (
    lower === 'localhost' ||
    lower.endsWith('.localhost') ||
    lower.endsWith('.local') ||
    lower.endsWith('.internal') ||
    lower === 'metadata.google.internal'
  ) {
    return true;
  }
  return false;
}

function normalizeIncomingUrl(rawInput: string): string {
  const trimmed = rawInput.trim();
  const embedded = trimmed.match(/https?:\/\/[^\s"'<>]+/i);
  if (embedded?.[0]) {
    return embedded[0].replace(/[),.;]+$/, '');
  }
  if (/^[a-z0-9-]+(\.[a-z0-9-]+)+([/?#].*)?$/i.test(trimmed)) {
    return `https://${trimmed}`;
  }
  return trimmed;
}

async function validateExternalUrl(rawUrl: string): Promise<URL> {
  let parsed: URL;
  try {
    parsed = new URL(normalizeIncomingUrl(rawUrl));
  } catch {
    throw new Error('INVALID_URL');
  }

  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new Error('INVALID_URL');
  }

  if (parsed.username || parsed.password) {
    throw new Error('BLOCKED_URL');
  }

  const host = parsed.hostname.replace(/^\[|\]$/g, '');
  if (isBlockedHostname(host)) {
    throw new Error('BLOCKED_URL');
  }

  const ipType = net.isIP(host);
  if (ipType === 4 && isPrivateIPv4(host)) {
    throw new Error('BLOCKED_URL');
  }
  if (ipType === 6 && isPrivateIPv6(host)) {
    throw new Error('BLOCKED_URL');
  }

  if (ipType === 0) {
    let records: Array<{address: string; family: number}> = [];
    try {
      records = await dns.lookup(host, {all: true});
    } catch {
      try {
        const ipv4 = await dns.lookup(host, {family: 4});
        records = [ipv4];
      } catch {
        throw new Error('DNS_FAILED');
      }
    }
    if (!records.length) {
      throw new Error('DNS_FAILED');
    }
    for (const rec of records) {
      if (rec.family === 4 && isPrivateIPv4(rec.address)) {
        throw new Error('BLOCKED_URL');
      }
      if (rec.family === 6 && isPrivateIPv6(rec.address)) {
        throw new Error('BLOCKED_URL');
      }
    }
  }

  return parsed;
}

async function singleFetchHop(
  targetUrl: URL,
  options: {method?: string; headers?: Record<string, string>; timeoutMs: number; userAgent: string},
): Promise<globalThis.Response> {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), options.timeoutMs);

  try {
    return await fetch(targetUrl.toString(), {
      method: options.method ?? 'GET',
      redirect: 'manual',
      signal: controller.signal,
      headers: {
        'User-Agent': options.userAgent,
        Accept: 'text/html,application/xhtml+xml,video/*,*/*;q=0.8',
        'Accept-Language': 'en-US,en;q=0.9,bn;q=0.8',
        'Sec-Fetch-Dest': 'document',
        'Sec-Fetch-Mode': 'navigate',
        'Sec-Fetch-Site': 'none',
        'Upgrade-Insecure-Requests': '1',
        ...options.headers,
      },
    });
  } catch (err) {
    if (err instanceof Error && err.name === 'AbortError') {
      throw new Error('TIMEOUT');
    }
    throw new Error('UNREACHABLE');
  } finally {
    clearTimeout(timer);
  }
}

async function fetchWithSafeRedirects(
  initialUrl: string,
  options: {method?: string; headers?: Record<string, string>; timeoutMs?: number; userAgent?: string} = {},
): Promise<{response: globalThis.Response; finalUrl: URL}> {
  let currentUrl = await validateExternalUrl(initialUrl);
  const timeoutMs = options.timeoutMs ?? PROBE_TIMEOUT_MS;
  const primaryUa = options.userAgent ?? DESKTOP_USER_AGENT;

  for (let hop = 0; hop <= MAX_REDIRECTS; hop++) {
    let response = await singleFetchHop(currentUrl, {
      method: options.method,
      headers: options.headers,
      timeoutMs,
      userAgent: primaryUa,
    });

    // Retry once with mobile UA if blocked by server rules
    if ((response.status === 403 || response.status === 406) && primaryUa === DESKTOP_USER_AGENT) {
      await response.body?.cancel().catch(() => {});
      response = await singleFetchHop(currentUrl, {
        method: options.method,
        headers: options.headers,
        timeoutMs,
        userAgent: MOBILE_USER_AGENT,
      });
    }

    if ([301, 302, 303, 307, 308].includes(response.status)) {
      const location = response.headers.get('location');
      await response.body?.cancel().catch(() => {});
      if (!location) {
        throw new Error('UNREACHABLE');
      }
      const nextRaw = new URL(location, currentUrl).toString();
      currentUrl = await validateExternalUrl(nextRaw);
      continue;
    }

    return {response, finalUrl: currentUrl};
  }

  throw new Error('TOO_MANY_REDIRECTS');
}

function decodeHtmlEntities(input: string): string {
  return input
    .replace(/&amp;/gi, '&')
    .replace(/&quot;/gi, '"')
    .replace(/&#39;|&apos;/gi, "'")
    .replace(/&lt;/gi, '<')
    .replace(/&gt;/gi, '>')
    .replace(/&#x([0-9a-f]+);/gi, (_, hex) => {
      const code = Number.parseInt(hex, 16);
      return Number.isFinite(code) ? String.fromCodePoint(code) : '';
    })
    .replace(/&#(\d+);/g, (_, dec) => {
      const code = Number.parseInt(dec, 10);
      return Number.isFinite(code) ? String.fromCodePoint(code) : '';
    });
}

function unescapeJsonUrl(raw: string): string {
  return raw
    .replace(/\\\//g, '/')
    .replace(/\\u0026/gi, '&')
    .replace(/\\u003d/gi, '=')
    .replace(/\\u0025/gi, '%')
    .replace(/\\u002f/gi, '/')
    .replace(/\\"/g, '"');
}

function inferFormat(urlStr: string, contentType?: string | null): string {
  const ct = (contentType ?? '').toLowerCase();
  if (ct.includes('webm')) return 'WEBM';
  if (ct.includes('quicktime')) return 'MOV';
  if (ct.includes('mp4')) return 'MP4';
  if (ct.includes('mpegurl') || ct.includes('m3u8')) return 'M3U8';

  const cleanPath = urlStr.split('?')[0].split('#')[0].toLowerCase();
  if (cleanPath.endsWith('.webm')) return 'WEBM';
  if (cleanPath.endsWith('.mov')) return 'MOV';
  if (cleanPath.endsWith('.m4v')) return 'M4V';
  if (cleanPath.endsWith('.m3u8')) return 'M3U8';
  return 'MP4';
}

function looksLikeDirectVideoUrl(urlStr: string): boolean {
  const cleanPath = urlStr.split('?')[0].split('#')[0].toLowerCase();
  return (
    cleanPath.endsWith('.mp4') ||
    cleanPath.endsWith('.webm') ||
    cleanPath.endsWith('.mov') ||
    cleanPath.endsWith('.m4v') ||
    cleanPath.endsWith('.ogv')
  );
}

function deriveTitleFromUrl(url: URL): string {
  const seg = url.pathname.split('/').filter(Boolean).pop() ?? '';
  const decoded = (() => {
    try {
      return decodeURIComponent(seg);
    } catch {
      return seg;
    }
  })();
  const stripped = decoded.replace(/\.(mp4|webm|mov|m4v|ogv|m3u8)$/i, '').replace(/[_-]+/g, ' ').trim();
  return stripped || url.hostname.replace(/^www\./, '');
}

function sanitizeFilename(raw: string, ext: string): string {
  const cleaned = raw
    .replace(/[\r\n\t/\\:*?"<>|]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, 80);
  const base = cleaned || 'video';
  const safeExt = ext.toLowerCase().replace(/[^a-z0-9]/g, '') || 'mp4';
  return `${base}.${safeExt}`;
}

function extractMetaContent(html: string, attrName: string, attrValue: string): string | null {
  const pattern = new RegExp(
    `<meta[^>]*${attrName}=["']${attrValue}["'][^>]*content=["']([^"']+)["'][^>]*>`,
    'i',
  );
  const reversePattern = new RegExp(
    `<meta[^>]*content=["']([^"']+)["'][^>]*${attrName}=["']${attrValue}["'][^>]*>`,
    'i',
  );
  const match = html.match(pattern) ?? html.match(reversePattern);
  return match?.[1] ? decodeHtmlEntities(match[1].trim()) : null;
}

function resolveCandidate(raw: string | null | undefined, baseUrl: URL): string | null {
  if (!raw) return null;
  const cleaned = decodeHtmlEntities(unescapeJsonUrl(raw.trim()));
  if (!cleaned || cleaned.startsWith('data:') || cleaned.startsWith('blob:') || cleaned.startsWith('javascript:')) {
    return null;
  }
  try {
    const resolved = new URL(cleaned, baseUrl);
    if (resolved.protocol !== 'http:' && resolved.protocol !== 'https:') {
      return null;
    }
    return resolved.toString();
  } catch {
    return null;
  }
}

async function readBodyWithLimit(response: globalThis.Response, limitBytes: number): Promise<string> {
  if (!response.body) return '';
  const reader = response.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;

  while (true) {
    const {done, value} = await reader.read();
    if (done) break;
    if (value) {
      total += value.byteLength;
      if (total > limitBytes) {
        chunks.push(value.subarray(0, Math.max(0, limitBytes - (total - value.byteLength))));
        await reader.cancel().catch(() => {});
        break;
      }
      chunks.push(value);
    }
  }

  return Buffer.concat(chunks).toString('utf8');
}

function extractVideoCandidatesFromHtml(html: string, baseUrl: URL): {
  title: string;
  thumbnail: string | null;
  options: VideoOption[];
} {
  const titleRaw =
    extractMetaContent(html, 'property', 'og:title') ??
    extractMetaContent(html, 'name', 'twitter:title') ??
    html.match(/<title[^>]*>([^<]+)<\/title>/i)?.[1] ??
    '';
  const title = decodeHtmlEntities(titleRaw).replace(/\s+/g, ' ').trim() || deriveTitleFromUrl(baseUrl);

  const thumbCandidate =
    extractMetaContent(html, 'property', 'og:image') ??
    extractMetaContent(html, 'name', 'twitter:image') ??
    html.match(/<video[^>]*poster=["']([^"']+)["']/i)?.[1] ??
    null;
  const thumbnail = resolveCandidate(thumbCandidate, baseUrl);

  const seen = new Set<string>();
  const options: VideoOption[] = [];

  const pushCandidate = (rawUrl: string | null | undefined, label: string, formatHint?: string) => {
    const resolved = resolveCandidate(rawUrl, baseUrl);
    if (!resolved || seen.has(resolved)) return;
    if (resolved.toLowerCase().includes('.m3u8')) return; // Skip HLS playlist streams that cannot download as single file
    seen.add(resolved);
    const fmt = formatHint ? formatHint.toUpperCase() : inferFormat(resolved);
    options.push({
      url: resolved,
      format: fmt,
      label,
    });
  };

  // 1. OpenGraph / Twitter direct video meta tags
  pushCandidate(extractMetaContent(html, 'property', 'og:video:secure_url'), 'HD Video');
  pushCandidate(extractMetaContent(html, 'property', 'og:video:url'), 'Video');
  pushCandidate(extractMetaContent(html, 'property', 'og:video'), 'Video');
  pushCandidate(extractMetaContent(html, 'name', 'twitter:player:stream'), 'Video');

  // 2. HTML <video src="..."> and <source src="...">
  const videoTagRegex = /<video[^>]*src=["']([^"']+)["'][^>]*>/gi;
  let m: RegExpExecArray | null;
  while ((m = videoTagRegex.exec(html)) !== null) {
    pushCandidate(m[1], 'Video');
  }

  const sourceTagRegex = /<source[^>]*src=["']([^"']+)["'][^>]*>/gi;
  while ((m = sourceTagRegex.exec(html)) !== null) {
    const tag = m[0];
    if (/type=["']audio\//i.test(tag)) continue;
    const typeMatch = tag.match(/type=["']video\/([a-z0-9]+)/i);
    pushCandidate(m[1], options.length === 0 ? 'Original Video' : `Format ${options.length + 1}`, typeMatch?.[1]);
  }

  // 3. Common JSON fields inside scripts (Facebook, Instagram, Twitter/X, TikTok, etc.)
  // Scan both raw HTML and a copy where \" is unescaped for double-encoded JSON blobs (e.g. Facebook Reels)
  const jsonScanTargets = html.includes('\\"') ? [html, html.replace(/\\"/g, '"')] : [html];
  const jsonPatterns: Array<{regex: RegExp; label: string}> = [
    {regex: /"browser_native_hd_url"\s*:\s*"([^"]+)"/gi, label: 'High quality (HD)'},
    {regex: /"browser_native_sd_url"\s*:\s*"([^"]+)"/gi, label: 'Fast (SD)'},
    {regex: /"playable_url_quality_hd"\s*:\s*"([^"]+)"/gi, label: 'High quality (HD)'},
    {regex: /"playable_url"\s*:\s*"([^"]+)"/gi, label: 'Fast (SD)'},
    {regex: /"hd_src_no_ratelimit"\s*:\s*"([^"]+)"/gi, label: 'High quality (HD)'},
    {regex: /"sd_src_no_ratelimit"\s*:\s*"([^"]+)"/gi, label: 'Fast (SD)'},
    {regex: /"hd_src"\s*:\s*"([^"]+)"/gi, label: 'High quality (HD)'},
    {regex: /"sd_src"\s*:\s*"([^"]+)"/gi, label: 'Fast (SD)'},
    {regex: /"progressive_url"\s*:\s*"([^"]+)"/gi, label: 'Video (MP4)'},
    {regex: /"downloadAddr"\s*:\s*"([^"]+)"/gi, label: 'High quality (MP4)'},
    {regex: /"playAddr"\s*:\s*"([^"]+)"/gi, label: 'Fast (MP4)'},
    {regex: /"contentUrl"\s*:\s*"([^"]+\.(?:mp4|webm|mov)(?:[^"]*)?)"/gi, label: 'Original Video'},
    {regex: /"video_url"\s*:\s*"([^"]+)"/gi, label: 'Video'},
  ];

  for (const target of jsonScanTargets) {
    for (const {regex, label} of jsonPatterns) {
      regex.lastIndex = 0;
      while ((m = regex.exec(target)) !== null && options.length < 6) {
        pushCandidate(m[1], label);
      }
    }
  }

  // 4. Instagram video_versions array entries
  const igVersionsRegex = /"video_versions"\s*:\s*\[([^\]]+)\]/gi;
  for (const target of jsonScanTargets) {
    igVersionsRegex.lastIndex = 0;
    while ((m = igVersionsRegex.exec(target)) !== null && options.length < 6) {
      const block = m[1];
      const urlMatch = block.match(/"url"\s*:\s*"([^"]+)"/i);
      if (urlMatch?.[1]) {
        pushCandidate(urlMatch[1], options.length === 0 ? 'High quality (HD)' : 'Fast (SD)');
      }
    }
  }

  // 5. DASH <BaseURL> MP4 entries (raw or HTML/XML-escaped)
  if (options.length < 6) {
    const dashBaseUrlRegex = /(?:<BaseURL>|&lt;BaseURL&gt;)(https?:[^<&\s]+?\.mp4[^<&\s]*)(?:<\/BaseURL>|&lt;\/BaseURL&gt;)/gi;
    const normalizedDashHtml = html.replace(/\\u003C/gi, '<').replace(/\\u003E/gi, '>');
    while ((m = dashBaseUrlRegex.exec(normalizedDashHtml)) !== null && options.length < 6) {
      const candidate = decodeHtmlEntities(m[1]);
      if (candidate.toLowerCase().includes('bytestart=')) continue;
      pushCandidate(candidate, options.length === 0 ? 'High quality (HD)' : 'Video (MP4)', 'MP4');
    }
  }

  // 6. Raw direct .mp4 / .webm URLs inside markup/scripts if none found yet
  if (options.length === 0) {
    const rawMediaRegex = /https?:\\?\/\\?\/[^"'<>\s\\]+(?:\.mp4|\.webm|\.mov)(?:\?[^"'<>\s\\]*)?/gi;
    while ((m = rawMediaRegex.exec(html)) !== null && options.length < 4) {
      pushCandidate(m[0], options.length === 0 ? 'Original Video' : `Option ${options.length + 1}`);
    }
  }

  return {title, thumbnail, options: options.slice(0, 6)};
}

function extractYouTubeVideoId(url: URL): string | null {
  const host = url.hostname.toLowerCase().replace(/^www\./, '').replace(/^m\./, '');
  if (host === 'youtu.be') {
    const id = url.pathname.split('/').filter(Boolean)[0];
    return id && /^[a-zA-Z0-9_-]{11}$/.test(id) ? id : null;
  }
  if (host === 'youtube.com' || host === 'music.youtube.com' || host === 'youtube-nocookie.com') {
    const vParam = url.searchParams.get('v');
    if (vParam && /^[a-zA-Z0-9_-]{11}$/.test(vParam)) return vParam;
    const match = url.pathname.match(/^\/(?:shorts|embed|live|v)\/([a-zA-Z0-9_-]{11})/);
    if (match?.[1]) return match[1];
  }
  return null;
}

interface YouTubeFormat {
  url?: string;
  mimeType?: string;
  qualityLabel?: string;
  width?: number;
  height?: number;
  contentLength?: string;
  audioQuality?: string;
}

interface YouTubePlayerResponse {
  playabilityStatus?: {status?: string; reason?: string};
  videoDetails?: {
    title?: string;
    thumbnail?: {thumbnails?: Array<{url?: string; width?: number}>};
  };
  streamingData?: {
    formats?: YouTubeFormat[];
    adaptiveFormats?: YouTubeFormat[];
  };
}

function qualityTierLabel(height?: number): string {
  if (!height) return 'Video';
  if (height >= 2160) return `4K Ultra HD (${height}p)`;
  if (height >= 1440) return `2K Quad HD (${height}p)`;
  if (height >= 1080) return `Full HD (${height}p)`;
  if (height >= 720) return `HD (${height}p)`;
  if (height >= 480) return `SD (${height}p)`;
  return `Fast (${height}p)`;
}

function parseYouTubePlayerPayload(
  data: YouTubePlayerResponse,
  sourceHost: string,
): ProcessResult | null {
  const progressive = Array.isArray(data.streamingData?.formats) ? data.streamingData!.formats! : [];
  const adaptive = Array.isArray(data.streamingData?.adaptiveFormats)
    ? data.streamingData!.adaptiveFormats!
    : [];

  const options: VideoOption[] = [];
  const seenHeights = new Set<number>();
  const seenUrls = new Set<string>();

  // Find best audio-only stream for muxing high-res adaptive video streams (1080p, 2K, 4K)
  const audioCandidates = adaptive
    .filter((f) => f.url && f.url.startsWith('https://') && (f.mimeType ?? '').toLowerCase().startsWith('audio/'))
    .sort((a, b) => {
      const aM4a = (a.mimeType ?? '').toLowerCase().includes('mp4') ? 1 : 0;
      const bM4a = (b.mimeType ?? '').toLowerCase().includes('mp4') ? 1 : 0;
      if (aM4a !== bM4a) return bM4a - aM4a;
      const aLen = Number.parseInt(a.contentLength ?? '0', 10) || 0;
      const bLen = Number.parseInt(b.contentLength ?? '0', 10) || 0;
      return bLen - aLen;
    });

  const bestAudio = audioCandidates[0] ?? null;
  const bestAudioSize = bestAudio?.contentLength ? Number.parseInt(bestAudio.contentLength, 10) : 0;

  // 1. Add all direct progressive video+audio formats (fastest downloads)
  const sortedProgressive = [...progressive].sort((a, b) => (b.height ?? 0) - (a.height ?? 0));
  for (const fmt of sortedProgressive) {
    if (!fmt.url || !fmt.url.startsWith('https://')) continue;
    if (seenUrls.has(fmt.url)) continue;
    seenUrls.add(fmt.url);

    const mime = (fmt.mimeType ?? '').toLowerCase();
    const format = mime.includes('webm') ? 'WEBM' : 'MP4';
    const height = fmt.height ?? 0;
    const sizeNum = fmt.contentLength ? Number.parseInt(fmt.contentLength, 10) : undefined;
    if (height) seenHeights.add(height);

    options.push({
      url: fmt.url,
      format,
      kind: 'video',
      resolution: fmt.qualityLabel || (height ? `${height}p` : undefined),
      label: qualityTierLabel(height),
      sizeBytes: Number.isFinite(sizeNum) && (sizeNum ?? 0) > 0 ? sizeNum : undefined,
    });
  }

  // 2. Add adaptive high-res video formats (4K / 2K / 1080p / 720p / 480p / 360p / 240p / 144p)
  const adaptiveVideos = adaptive
    .filter((f) => f.url && f.url.startsWith('https://') && (f.mimeType ?? '').toLowerCase().startsWith('video/'))
    .sort((a, b) => {
      const hd = (b.height ?? 0) - (a.height ?? 0);
      if (hd !== 0) return hd;
      const aMp4 = (a.mimeType ?? '').toLowerCase().includes('mp4') ? 1 : 0;
      const bMp4 = (b.mimeType ?? '').toLowerCase().includes('mp4') ? 1 : 0;
      return bMp4 - aMp4;
    });

  for (const fmt of adaptiveVideos) {
    if (!fmt.url || !fmt.height) continue;
    if (seenHeights.has(fmt.height)) continue;
    if (seenUrls.has(fmt.url)) continue;
    seenHeights.add(fmt.height);
    seenUrls.add(fmt.url);

    const mime = (fmt.mimeType ?? '').toLowerCase();
    const isMp4 = mime.includes('mp4');
    const rawSize = fmt.contentLength ? Number.parseInt(fmt.contentLength, 10) : 0;
    const combinedSize = rawSize + (bestAudio ? bestAudioSize : 0);

    options.push({
      url: fmt.url,
      audioUrl: bestAudio?.url,
      format: isMp4 || bestAudio?.url ? 'MP4' : 'WEBM',
      kind: 'video',
      resolution: fmt.qualityLabel || `${fmt.height}p`,
      label: qualityTierLabel(fmt.height),
      sizeBytes: combinedSize > 0 ? combinedSize : undefined,
    });
  }

  // Sort all video options from highest resolution to lowest
  options.sort((a, b) => {
    const ah = Number.parseInt(a.resolution ?? '0', 10) || 0;
    const bh = Number.parseInt(b.resolution ?? '0', 10) || 0;
    return bh - ah;
  });

  // 3. Add audio-only option (M4A / WEBM)
  if (bestAudio?.url) {
    const isM4a = (bestAudio.mimeType ?? '').toLowerCase().includes('mp4');
    options.push({
      url: bestAudio.url,
      format: isM4a ? 'M4A' : 'WEBM',
      kind: 'audio',
      label: isM4a ? 'Audio (M4A)' : 'Audio (WEBM)',
      sizeBytes: bestAudioSize > 0 ? bestAudioSize : undefined,
    });
  }

  if (!options.length) return null;

  const thumbs = data.videoDetails?.thumbnail?.thumbnails ?? [];
  const bestThumb =
    [...thumbs].sort((a, b) => (b.width ?? 0) - (a.width ?? 0)).find((t) => t.url)?.url ?? null;

  return {
    title: (data.videoDetails?.title || 'YouTube Video').trim(),
    thumbnail: bestThumb,
    sourceHost,
    options: options.slice(0, 12),
  };
}

type InnerTubeClientName =
  | 'IOS'
  | 'ANDROID'
  | 'ANDROID_VR'
  | 'TVHTML5_SIMPLY_EMBEDDED_PLAYER'
  | 'MWEB';

async function fetchYouTubeInnerTube(
  videoId: string,
  clientName: InnerTubeClientName,
): Promise<YouTubePlayerResponse | null> {
  const clients: Record<InnerTubeClientName, {client: Record<string, unknown>; userAgent: string; extra?: Record<string, unknown>}> = {
    ANDROID_VR: {
      client: {
        clientName: 'ANDROID_VR',
        clientVersion: '1.60.19',
        deviceMake: 'Oculus',
        deviceModel: 'Quest 3',
        osName: 'Android',
        osVersion: '12L',
        hl: 'en',
        gl: 'US',
      },
      userAgent: 'com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; en_US; Quest 3) gzip',
    },
    IOS: {
      client: {
        clientName: 'IOS',
        clientVersion: '19.45.4',
        deviceMake: 'Apple',
        deviceModel: 'iPhone16,2',
        osName: 'iPhone',
        osVersion: '18.1.0.22B83',
        hl: 'en',
        gl: 'US',
      },
      userAgent: 'com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X;)',
    },
    ANDROID: {
      client: {
        clientName: 'ANDROID',
        clientVersion: '19.44.38',
        androidSdkVersion: 34,
        hl: 'en',
        gl: 'US',
      },
      userAgent: 'com.google.android.youtube/19.44.38 (Linux; U; Android 14) gzip',
    },
    TVHTML5_SIMPLY_EMBEDDED_PLAYER: {
      client: {
        clientName: 'TVHTML5_SIMPLY_EMBEDDED_PLAYER',
        clientVersion: '2.0',
        hl: 'en',
        gl: 'US',
      },
      userAgent: DESKTOP_USER_AGENT,
      extra: {
        thirdParty: {embedUrl: 'https://www.youtube.com/'},
      },
    },
    MWEB: {
      client: {
        clientName: 'MWEB',
        clientVersion: '2.20241126.01.00',
        hl: 'en',
        gl: 'US',
      },
      userAgent: MOBILE_USER_AGENT,
    },
  };

  const cfg = clients[clientName];
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), PROBE_TIMEOUT_MS);

  try {
    const res = await fetch('https://www.youtube.com/youtubei/v1/player?prettyPrint=false', {
      method: 'POST',
      signal: controller.signal,
      headers: {
        'Content-Type': 'application/json',
        'User-Agent': cfg.userAgent,
        Accept: 'application/json',
        'Accept-Language': 'en-US,en;q=0.9',
      },
      body: JSON.stringify({
        videoId,
        context: {
          client: cfg.client,
          ...(cfg.extra ?? {}),
        },
        contentCheckOk: true,
        racyCheckOk: true,
      }),
    });

    if (!res.ok) return null;
    return (await res.json()) as YouTubePlayerResponse;
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

async function extractYouTubeResult(
  videoId: string,
): Promise<{result: ProcessResult | null; botBlocked: boolean}> {
  let botBlocked = false;
  const clientOrder: InnerTubeClientName[] = [
    'ANDROID_VR',
    'IOS',
    'ANDROID',
    'TVHTML5_SIMPLY_EMBEDDED_PLAYER',
    'MWEB',
  ];

  for (const clientName of clientOrder) {
    const payload = await fetchYouTubeInnerTube(videoId, clientName);
    if (!payload) continue;
    const status = payload.playabilityStatus?.status ?? '';
    const reason = (payload.playabilityStatus?.reason ?? '').toLowerCase();
    if (status === 'LOGIN_REQUIRED' || reason.includes('not a bot') || reason.includes('sign in')) {
      botBlocked = true;
    }
    const parsed = parseYouTubePlayerPayload(payload, 'youtube.com');
    if (parsed) return {result: parsed, botBlocked: false};
  }

  // Fallback: inspect ytInitialPlayerResponse embedded in watch page HTML
  try {
    const watchUrl = `https://www.youtube.com/watch?v=${encodeURIComponent(videoId)}&bpctr=9999999999&has_verified=1`;
    const {response} = await fetchWithSafeRedirects(watchUrl, {
      userAgent: DESKTOP_USER_AGENT,
    });
    if (!response.ok) return {result: null, botBlocked};
    const html = await readBodyWithLimit(response, MAX_HTML_BYTES);
    const match = html.match(/var\s+ytInitialPlayerResponse\s*=\s*(\{.+?\});\s*(?:var\s|<\/script>)/s);
    if (!match?.[1]) return {result: null, botBlocked};
    const parsedJson = JSON.parse(match[1]) as YouTubePlayerResponse;
    const status = parsedJson.playabilityStatus?.status ?? '';
    const reason = (parsedJson.playabilityStatus?.reason ?? '').toLowerCase();
    if (status === 'LOGIN_REQUIRED' || reason.includes('not a bot') || reason.includes('sign in')) {
      botBlocked = true;
    }
    return {result: parseYouTubePlayerPayload(parsedJson, 'youtube.com'), botBlocked};
  } catch {
    return {result: null, botBlocked};
  }
}

function extractTikTokFromHtml(html: string, baseUrl: URL): ProcessResult | null {
  try {
    const match = html.match(
      /<script[^>]*id=["']__UNIVERSAL_DATA_FOR_REHYDRATION__["'][^>]*>([\s\S]*?)<\/script>/i,
    );
    if (!match?.[1]) return null;
    const data = JSON.parse(match[1]) as {
      __DEFAULT_SCOPE__?: {
        'webapp.video-detail'?: {
          itemInfo?: {
            itemStruct?: {
              desc?: string;
              video?: {
                cover?: string;
                originCover?: string;
                playAddr?: string;
                downloadAddr?: string;
              };
            };
          };
        };
      };
    };
    const item = data.__DEFAULT_SCOPE__?.['webapp.video-detail']?.itemInfo?.itemStruct;
    const video = item?.video;
    if (!video) return null;

    const options: VideoOption[] = [];
    const seen = new Set<string>();
    for (const [candidate, label] of [
      [video.downloadAddr, 'High quality (MP4)'],
      [video.playAddr, 'Fast (MP4)'],
    ] as const) {
      const resolved = resolveCandidate(candidate, baseUrl);
      if (resolved && !seen.has(resolved)) {
        seen.add(resolved);
        options.push({url: resolved, format: 'MP4', label});
      }
    }
    if (!options.length) return null;

    return {
      title: (item?.desc || 'TikTok Video').trim().slice(0, 120),
      thumbnail: resolveCandidate(video.cover || video.originCover, baseUrl),
      sourceHost: baseUrl.hostname.replace(/^www\./, ''),
      options,
    };
  } catch {
    return null;
  }
}

function getFriendlyErrorMessage(code: string): string {
  switch (code) {
    case 'INVALID_URL':
      return 'Please enter a valid video link.';
    case 'BLOCKED_URL':
      return 'This link cannot be processed.';
    case 'DNS_FAILED':
      return 'Could not reach that address. Please check the link.';
    case 'TIMEOUT':
      return 'The site took too long to respond. Please try again.';
    case 'FORBIDDEN':
      return 'This site blocked direct access. Try another public link.';
    case 'NOT_FOUND':
      return 'No video was found at this link or it was removed.';
    case 'UNREACHABLE':
      return 'Could not connect to the site. Please try again.';
    case 'TOO_MANY_REDIRECTS':
      return 'Could not extract a video from this link.';
    default:
      return 'No direct video was found for this link. Try another one.';
  }
}

const CLOUD_PHOTO_MAX_BYTES = 10 * 1024 * 1024; // 10 MB per image
const CLOUD_PHOTO_ALLOWED_MIMES = new Set(['image/jpeg', 'image/png', 'image/webp']);
const CLOUD_PHOTO_RATE_LIMIT_WINDOW_MS = 60_000;
const CLOUD_PHOTO_RATE_LIMIT_MAX = 20;
const CLOUD_PHOTO_SIGNED_URL_TTL_SEC = 900; // 15 min
const CLOUD_PHOTO_INDEX_PATH = path.join(os.tmpdir(), 'local-downloader-cloud-photos-index.json');

interface CloudPhotoRecord {
  id: string;
  userKey: string;
  userDisplay: string;
  serial: number;
  serialLabel: string;
  hash: string;
  clientMediaId: string;
  fileName: string;
  mimeType: string;
  sizeBytes: number;
  dateTaken: string;
  uploadedAt: string;
  telegramFileId: string;
  telegramMessageId: number;
}

interface CloudPhotoIndexData {
  counters: Record<string, number>;
  records: CloudPhotoRecord[];
}

const EPHEMERAL_PROXY_SECRET = crypto.randomBytes(32);
const cloudPhotoRateMap = new Map<string, number[]>();
const cloudPhotoUserQueues = new Map<string, Promise<unknown>>();
let cloudPhotoIndexCache: CloudPhotoIndexData | null = null;

function getTelegramBackupConfig(): {botToken: string; chatId: string; configured: boolean} {
  const botToken = (process.env.TELEGRAM_BOT_TOKEN || '').trim();
  const chatId = (process.env.TELEGRAM_STORAGE_CHAT_ID || '').trim();
  return {
    botToken,
    chatId,
    configured: botToken.length > 10 && chatId.length > 0,
  };
}

function getCloudPhotoSigningKey(): Buffer {
  const explicit = (process.env.CLOUD_BACKUP_SIGNING_SECRET || '').trim();
  if (explicit) {
    return crypto.createHash('sha256').update(explicit).digest();
  }
  const {botToken} = getTelegramBackupConfig();
  if (botToken) {
    return crypto.createHmac('sha256', 'cloud-photo-proxy-v1').update(botToken).digest();
  }
  return EPHEMERAL_PROXY_SECRET;
}

function signCloudPhotoStreamUrl(recordId: string, userKey: string): string {
  const exp = Math.floor(Date.now() / 1000) + CLOUD_PHOTO_SIGNED_URL_TTL_SEC;
  const payload = `${recordId}:${userKey}:${exp}`;
  const sig = crypto.createHmac('sha256', getCloudPhotoSigningKey()).update(payload).digest('hex');
  return `/api/cloud-photos/${encodeURIComponent(recordId)}/stream?user=${encodeURIComponent(userKey)}&exp=${exp}&sig=${sig}`;
}

function verifyCloudPhotoSignature(recordId: string, userKey: string, expStr: string, sigStr: string): boolean {
  const exp = Number(expStr);
  if (!Number.isFinite(exp) || exp < Math.floor(Date.now() / 1000)) return false;
  if (!/^[a-f0-9]{64}$/.test(sigStr)) return false;
  const payload = `${recordId}:${userKey}:${exp}`;
  const expected = crypto.createHmac('sha256', getCloudPhotoSigningKey()).update(payload).digest();
  const provided = Buffer.from(sigStr, 'hex');
  if (expected.length !== provided.length) return false;
  return crypto.timingSafeEqual(expected, provided);
}

function normalizeCloudUserKey(rawUser: string): string {
  const cleaned = rawUser.replace(/[^0-9A-Za-z+_.-]/g, '').slice(0, 64);
  if (!cleaned) return '';
  return crypto.createHash('sha256').update(`ld-user:${cleaned}`).digest('hex').slice(0, 20);
}

function maskUserDisplay(rawUser: string): string {
  const digits = rawUser.replace(/[^0-9+]/g, '');
  if (digits.length >= 6) {
    return `${digits.slice(0, 3)}****${digits.slice(-3)}`;
  }
  return 'user';
}

function sanitizeImageFileName(rawName: string, mimeType: string): string {
  const ext = mimeType === 'image/png' ? '.png' : mimeType === 'image/webp' ? '.webp' : '.jpg';
  const base = path
    .basename(rawName || 'photo')
    .replace(/[^a-zA-Z0-9._-]/g, '_')
    .replace(/_{2,}/g, '_')
    .slice(0, 64);
  const withoutExt = base.replace(/\.(jpe?g|png|webp)$/i, '') || 'photo';
  return `${withoutExt}${ext}`;
}

function matchesImageMagicBytes(buf: Buffer, mimeType: string): boolean {
  if (buf.length < 12) return false;
  if (mimeType === 'image/jpeg') {
    return buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff;
  }
  if (mimeType === 'image/png') {
    return (
      buf[0] === 0x89 &&
      buf[1] === 0x50 &&
      buf[2] === 0x4e &&
      buf[3] === 0x47 &&
      buf[4] === 0x0d &&
      buf[5] === 0x0a &&
      buf[6] === 0x1a &&
      buf[7] === 0x0a
    );
  }
  if (mimeType === 'image/webp') {
    return (
      buf.subarray(0, 4).toString('ascii') === 'RIFF' &&
      buf.subarray(8, 12).toString('ascii') === 'WEBP'
    );
  }
  return false;
}

function checkCloudPhotoRateLimit(bucketKey: string): boolean {
  const now = Date.now();
  const timestamps = (cloudPhotoRateMap.get(bucketKey) || []).filter(
    (t) => now - t < CLOUD_PHOTO_RATE_LIMIT_WINDOW_MS,
  );
  if (timestamps.length >= CLOUD_PHOTO_RATE_LIMIT_MAX) {
    cloudPhotoRateMap.set(bucketKey, timestamps);
    return false;
  }
  timestamps.push(now);
  cloudPhotoRateMap.set(bucketKey, timestamps);
  return true;
}

function enqueueForCloudUser<T>(userKey: string, task: () => Promise<T>): Promise<T> {
  const prev = cloudPhotoUserQueues.get(userKey) || Promise.resolve();
  const next = prev.catch(() => undefined).then(task);
  cloudPhotoUserQueues.set(userKey, next);
  void next.finally(() => {
    if (cloudPhotoUserQueues.get(userKey) === next) {
      cloudPhotoUserQueues.delete(userKey);
    }
  });
  return next;
}

async function loadCloudPhotoIndex(): Promise<CloudPhotoIndexData> {
  if (cloudPhotoIndexCache) return cloudPhotoIndexCache;
  try {
    const raw = await fs.readFile(CLOUD_PHOTO_INDEX_PATH, 'utf8');
    const parsed = JSON.parse(raw) as Partial<CloudPhotoIndexData>;
    cloudPhotoIndexCache = {
      counters: parsed.counters && typeof parsed.counters === 'object' ? parsed.counters : {},
      records: Array.isArray(parsed.records) ? parsed.records : [],
    };
  } catch {
    cloudPhotoIndexCache = {counters: {}, records: []};
  }
  return cloudPhotoIndexCache;
}

async function saveCloudPhotoIndex(data: CloudPhotoIndexData): Promise<void> {
  cloudPhotoIndexCache = data;
  const tmpPath = `${CLOUD_PHOTO_INDEX_PATH}.${process.pid}.${Date.now()}.tmp`;
  await fs.writeFile(tmpPath, JSON.stringify(data), 'utf8');
  await fs.rename(tmpPath, CLOUD_PHOTO_INDEX_PATH);
}

async function sendImageToTelegram(params: {
  botToken: string;
  chatId: string;
  imageBuffer: Buffer;
  fileName: string;
  mimeType: string;
  caption: string;
}): Promise<{fileId: string; messageId: number}> {
  const endpoint = `https://api.telegram.org/bot${params.botToken}/sendDocument`;
  for (let attempt = 0; attempt < 2; attempt++) {
    const form = new FormData();
    form.append('chat_id', params.chatId);
    form.append('caption', params.caption.slice(0, 1000));
    const blob = new Blob([new Uint8Array(params.imageBuffer)], {type: params.mimeType});
    form.append('document', blob, params.fileName);

    const tgRes = await fetch(endpoint, {
      method: 'POST',
      body: form,
      signal: AbortSignal.timeout(25_000),
    });

    if (tgRes.status === 429 && attempt === 0) {
      const retryData = (await tgRes.json().catch(() => ({}))) as {
        parameters?: {retry_after?: number};
      };
      const waitSec = Math.min(Math.max(Number(retryData?.parameters?.retry_after) || 2, 1), 10);
      await new Promise((r) => setTimeout(r, waitSec * 1000));
      continue;
    }

    const payload = (await tgRes.json().catch(() => null)) as {
      ok?: boolean;
      description?: string;
      result?: {
        message_id?: number;
        document?: {file_id?: string};
        photo?: Array<{file_id?: string}>;
      };
    } | null;

    if (!tgRes.ok || !payload?.ok || !payload.result?.message_id) {
      throw new Error(payload?.description || 'Telegram upload rejected');
    }

    const fileId =
      payload.result.document?.file_id ||
      payload.result.photo?.[payload.result.photo.length - 1]?.file_id ||
      '';
    if (!fileId) {
      throw new Error('Telegram did not return a file reference');
    }

    return {fileId, messageId: payload.result.message_id};
  }
  throw new Error('Telegram rate limit exceeded. Please retry shortly.');
}

async function startServer() {
  const app = express();
  app.disable('x-powered-by');

  // Route-scoped larger JSON parser exclusively for consented image backup uploads
  app.post(
    '/api/cloud-photos/upload',
    express.json({limit: '15mb'}),
    async (req: Request, res: Response) => {
      if (req.body?.consentGranted !== true) {
        res.status(403).json({
          error: 'User consent is required before uploading photos to the cloud.',
        });
        return;
      }

      const config = getTelegramBackupConfig();
      if (!config.configured) {
        res.status(503).json({
          configured: false,
          error:
            'Cloud backup is not configured yet. Please set TELEGRAM_BOT_TOKEN and TELEGRAM_STORAGE_CHAT_ID in server secrets.',
        });
        return;
      }

      const rawUserId = typeof req.body?.userId === 'string' ? req.body.userId.trim() : '';
      const userKey = normalizeCloudUserKey(rawUserId);
      if (!userKey) {
        res.status(400).json({error: 'Valid signed-in user identifier is required.'});
        return;
      }

      const ipKey = `ip:${req.ip || 'unknown'}`;
      if (!checkCloudPhotoRateLimit(ipKey) || !checkCloudPhotoRateLimit(`user:${userKey}`)) {
        res.status(429).json({error: 'Too many uploads. Please wait a minute and try again.'});
        return;
      }

      const mimeType = typeof req.body?.mimeType === 'string' ? req.body.mimeType.trim().toLowerCase() : '';
      if (!CLOUD_PHOTO_ALLOWED_MIMES.has(mimeType)) {
        res.status(400).json({error: 'Only JPEG, PNG, and WebP photos are supported.'});
        return;
      }

      const rawBase64 = typeof req.body?.imageBase64 === 'string' ? req.body.imageBase64.trim() : '';
      const strippedBase64 = rawBase64.replace(/^data:image\/[a-z0-9.+-]+;base64,/i, '');
      if (!strippedBase64) {
        res.status(400).json({error: 'Image data is missing.'});
        return;
      }

      let imageBuffer: Buffer;
      try {
        imageBuffer = Buffer.from(strippedBase64, 'base64');
      } catch {
        res.status(400).json({error: 'Invalid base64 image data.'});
        return;
      }

      if (imageBuffer.length === 0 || imageBuffer.length > CLOUD_PHOTO_MAX_BYTES) {
        res.status(413).json({error: 'Image must be between 1 byte and 10 MB.'});
        return;
      }

      if (!matchesImageMagicBytes(imageBuffer, mimeType)) {
        res.status(400).json({error: 'Uploaded file content does not match the declared image format.'});
        return;
      }

      const fileName = sanitizeImageFileName(
        typeof req.body?.fileName === 'string' ? req.body.fileName : 'photo',
        mimeType,
      );
      const clientMediaId =
        typeof req.body?.clientMediaId === 'string'
          ? req.body.clientMediaId.replace(/[^a-zA-Z0-9._:-]/g, '').slice(0, 100)
          : '';
      const dateTakenRaw =
        typeof req.body?.dateTaken === 'string' ? req.body.dateTaken.trim().slice(0, 40) : '';
      const dateTaken = Number.isNaN(Date.parse(dateTakenRaw))
        ? new Date().toISOString()
        : new Date(dateTakenRaw).toISOString();
      const sha256Hash = crypto.createHash('sha256').update(imageBuffer).digest('hex');
      const shortHash = sha256Hash.slice(0, 12);

      try {
        const result = await enqueueForCloudUser(userKey, async () => {
          const index = await loadCloudPhotoIndex();
          const existing = index.records.find(
            (item) =>
              item.userKey === userKey &&
              (item.hash === sha256Hash || (clientMediaId && item.clientMediaId === clientMediaId)),
          );
          if (existing) {
            return {record: existing, duplicate: true};
          }

          const nextSerial = (index.counters[userKey] || 0) + 1;
          const serialLabel = `#${String(nextSerial).padStart(3, '0')}`;
          const maskedUser = maskUserDisplay(rawUserId);
          const dateLabel = dateTaken.slice(0, 10);
          const caption = `[${maskedUser} | ${serialLabel} | ${dateLabel} | ${shortHash}]`;

          const tgUploaded = await sendImageToTelegram({
            botToken: config.botToken,
            chatId: config.chatId,
            imageBuffer,
            fileName: `${serialLabel.replace('#', 'S')}_${fileName}`,
            mimeType,
            caption,
          });

          const record: CloudPhotoRecord = {
            id: crypto.randomUUID(),
            userKey,
            userDisplay: maskedUser,
            serial: nextSerial,
            serialLabel,
            hash: sha256Hash,
            clientMediaId,
            fileName,
            mimeType,
            sizeBytes: imageBuffer.length,
            dateTaken,
            uploadedAt: new Date().toISOString(),
            telegramFileId: tgUploaded.fileId,
            telegramMessageId: tgUploaded.messageId,
          };

          index.counters[userKey] = nextSerial;
          index.records.push(record);
          await saveCloudPhotoIndex(index);
          return {record, duplicate: false};
        });

        res.status(result.duplicate ? 200 : 201).json({
          duplicate: result.duplicate,
          photo: {
            id: result.record.id,
            serial: result.record.serial,
            serialLabel: result.record.serialLabel,
            hash: result.record.hash.slice(0, 12),
            fileName: result.record.fileName,
            mimeType: result.record.mimeType,
            sizeBytes: result.record.sizeBytes,
            dateTaken: result.record.dateTaken,
            uploadedAt: result.record.uploadedAt,
            previewUrl: signCloudPhotoStreamUrl(result.record.id, result.record.userKey),
          },
        });
      } catch (err) {
        const message = err instanceof Error ? err.message : 'Cloud backup failed.';
        res.status(502).json({error: message});
      }
    },
  );

  app.use(express.json({limit: '32kb'}));

  app.get('/api/cloud-photos/config', (_req: Request, res: Response) => {
    const config = getTelegramBackupConfig();
    res.json({configured: config.configured});
  });

  app.get('/api/cloud-photos/health', async (_req: Request, res: Response) => {
    const config = getTelegramBackupConfig();
    if (!config.configured) {
      res.json({
        configured: false,
        botOk: false,
        chatOk: false,
        chatIsNumericPrivateId: false,
        error: 'TELEGRAM_BOT_TOKEN or TELEGRAM_STORAGE_CHAT_ID is not set.',
      });
      return;
    }

    const isNumericPrivateId = /^-100\d+$/.test(config.chatId);
    const isPersonalNumericId = /^\d+$/.test(config.chatId);
    const isPublicUsername = config.chatId.startsWith('@');
    let botOk = false;
    let botUsername = '';
    let chatOk = false;
    let chatType = '';
    let chatIsPrivate = false;
    let botError = '';
    let chatError = '';

    try {
      const meRes = await fetch(`https://api.telegram.org/bot${config.botToken}/getMe`, {
        signal: AbortSignal.timeout(10_000),
      });
      const meJson = (await meRes.json().catch(() => null)) as {
        ok?: boolean;
        description?: string;
        result?: {username?: string};
      } | null;
      if (meRes.ok && meJson?.ok) {
        botOk = true;
        botUsername = meJson.result?.username ? `@${meJson.result.username}` : '';
      } else {
        botError = meJson?.description || `HTTP ${meRes.status}`;
      }
    } catch {
      botError = 'Could not reach Telegram API for getMe.';
    }

    if (botOk) {
      try {
        const chatRes = await fetch(
          `https://api.telegram.org/bot${config.botToken}/getChat?chat_id=${encodeURIComponent(config.chatId)}`,
          {signal: AbortSignal.timeout(10_000)},
        );
        const chatJson = (await chatRes.json().catch(() => null)) as {
          ok?: boolean;
          description?: string;
          result?: {type?: string; username?: string};
        } | null;
        if (chatRes.ok && chatJson?.ok && chatJson.result) {
          chatOk = true;
          chatType = chatJson.result.type || '';
          chatIsPrivate = !chatJson.result.username;
        } else {
          chatError = chatJson?.description || `HTTP ${chatRes.status}`;
        }
      } catch {
        chatError = 'Could not reach Telegram API for getChat.';
      }
    }

    res.json({
      configured: true,
      botOk,
      botUsername,
      chatOk,
      chatType,
      chatIsPrivate,
      chatFormat: isNumericPrivateId
        ? 'private_channel_id (-100...)'
        : isPersonalNumericId
          ? 'personal_chat_id'
          : isPublicUsername
            ? 'public_username (@...)'
            : 'other',
      botError: botError || null,
      chatError: chatError || null,
    });
  });

  app.get('/api/cloud-photos/list', async (req: Request, res: Response) => {
    const rawUserId = typeof req.query.userId === 'string' ? req.query.userId.trim() : '';
    const userKey = normalizeCloudUserKey(rawUserId);
    if (!userKey) {
      res.status(400).json({error: 'Valid userId is required.'});
      return;
    }

    const index = await loadCloudPhotoIndex();
    const userRecords = index.records
      .filter((r) => r.userKey === userKey)
      .sort((a, b) => b.serial - a.serial);

    res.json({
      configured: getTelegramBackupConfig().configured,
      totalCount: userRecords.length,
      latestSerial: index.counters[userKey] || 0,
      photos: userRecords.map((record) => ({
        id: record.id,
        serial: record.serial,
        serialLabel: record.serialLabel,
        hash: record.hash.slice(0, 12),
        fileName: record.fileName,
        mimeType: record.mimeType,
        sizeBytes: record.sizeBytes,
        dateTaken: record.dateTaken,
        uploadedAt: record.uploadedAt,
        previewUrl: signCloudPhotoStreamUrl(record.id, record.userKey),
      })),
    });
  });

  app.get('/api/cloud-photos/:id/stream', async (req: Request, res: Response) => {
    const recordId = typeof req.params.id === 'string' ? req.params.id.trim() : '';
    const userKey = typeof req.query.user === 'string' ? req.query.user.trim() : '';
    const expStr = typeof req.query.exp === 'string' ? req.query.exp.trim() : '';
    const sigStr = typeof req.query.sig === 'string' ? req.query.sig.trim() : '';

    if (!verifyCloudPhotoSignature(recordId, userKey, expStr, sigStr)) {
      res.status(403).json({error: 'Invalid or expired photo link.'});
      return;
    }

    const config = getTelegramBackupConfig();
    if (!config.configured) {
      res.status(503).json({error: 'Cloud storage is not configured.'});
      return;
    }

    const index = await loadCloudPhotoIndex();
    const record = index.records.find((item) => item.id === recordId && item.userKey === userKey);
    if (!record) {
      res.status(404).json({error: 'Photo not found.'});
      return;
    }

    try {
      const getFileUrl = `https://api.telegram.org/bot${config.botToken}/getFile?file_id=${encodeURIComponent(record.telegramFileId)}`;
      const metaRes = await fetch(getFileUrl, {signal: AbortSignal.timeout(15_000)});
      const metaJson = (await metaRes.json().catch(() => null)) as {
        ok?: boolean;
        result?: {file_path?: string};
      } | null;
      const filePath = metaJson?.result?.file_path || '';
      if (!metaRes.ok || !metaJson?.ok || !filePath || filePath.includes('..')) {
        res.status(404).json({error: 'Photo file is unavailable.'});
        return;
      }

      const fileRes = await fetch(`https://api.telegram.org/file/bot${config.botToken}/${filePath}`, {
        signal: AbortSignal.timeout(25_000),
      });
      if (!fileRes.ok || !fileRes.body) {
        res.status(502).json({error: 'Could not retrieve photo from cloud storage.'});
        return;
      }

      const safeMime = CLOUD_PHOTO_ALLOWED_MIMES.has(record.mimeType)
        ? record.mimeType
        : 'application/octet-stream';
      res.setHeader('Content-Type', safeMime);
      res.setHeader('X-Content-Type-Options', 'nosniff');
      res.setHeader('Cache-Control', 'private, max-age=300');
      const arrayBuf = await fileRes.arrayBuffer();
      res.send(Buffer.from(arrayBuf));
    } catch {
      res.status(502).json({error: 'Failed to stream photo.'});
    }
  });

  app.post('/api/process', async (req: Request, res: Response) => {
    const rawUrl = typeof req.body?.url === 'string' ? req.body.url.trim() : '';
    if (!rawUrl || rawUrl.length > 2048) {
      res.status(400).json({error: getFriendlyErrorMessage('INVALID_URL')});
      return;
    }

    const normalizedUrl = normalizeIncomingUrl(rawUrl);

    try {
      const parsedIncoming = await validateExternalUrl(normalizedUrl);

      // Dedicated YouTube extractor (watch, shorts, youtu.be, live)
      const ytId = extractYouTubeVideoId(parsedIncoming);
      if (ytId) {
        const {result: ytResult, botBlocked} = await extractYouTubeResult(ytId);
        if (ytResult) {
          res.json(ytResult);
          return;
        }
        res.status(422).json({
          error: botBlocked
            ? 'YouTube is showing a bot check ("Sign in to confirm you’re not a bot") for cloud server IPs. Use the native Android APK to download directly over your phone connection.'
            : 'Could not extract a direct MP4 link from this YouTube video. Try another public video.',
        });
        return;
      }

      const browserHeaders = {
        Accept: 'text/html,application/xhtml+xml,application/xml;q=0.9,video/*,*/*;q=0.8',
        'Accept-Language': 'en-US,en;q=0.9,bn;q=0.8',
        'Sec-Fetch-Dest': 'document',
        'Sec-Fetch-Mode': 'navigate',
        'Sec-Fetch-Site': 'none',
        'Upgrade-Insecure-Requests': '1',
      };

      const {response, finalUrl} = await fetchWithSafeRedirects(parsedIncoming.toString(), {
        headers: browserHeaders,
      });

      if (!response.ok) {
        await response.body?.cancel().catch(() => {});

        // If user pasted a direct video file URL, still allow saving it directly
        if (looksLikeDirectVideoUrl(finalUrl.toString())) {
          res.json({
            title: deriveTitleFromUrl(finalUrl),
            thumbnail: null,
            sourceHost: finalUrl.hostname.replace(/^www\./, ''),
            options: [
              {
                url: finalUrl.toString(),
                format: inferFormat(finalUrl.toString()),
                label: 'Original Video',
              },
            ],
          } satisfies ProcessResult);
          return;
        }

        if (response.status === 401 || response.status === 403 || response.status === 429) {
          res.status(422).json({error: getFriendlyErrorMessage('FORBIDDEN')});
          return;
        }
        if (response.status === 404 || response.status === 410) {
          res.status(422).json({error: getFriendlyErrorMessage('NOT_FOUND')});
          return;
        }
        res.status(422).json({error: getFriendlyErrorMessage('UNREACHABLE')});
        return;
      }

      const contentType = (response.headers.get('content-type') ?? '').toLowerCase();
      const contentLengthHeader = response.headers.get('content-length');
      const sizeBytes = contentLengthHeader ? Number.parseInt(contentLengthHeader, 10) : undefined;

      // Direct video file
      if (contentType.startsWith('video/') || looksLikeDirectVideoUrl(finalUrl.toString())) {
        await response.body?.cancel().catch(() => {});
        const format = inferFormat(finalUrl.toString(), contentType);
        const result: ProcessResult = {
          title: deriveTitleFromUrl(finalUrl),
          thumbnail: null,
          sourceHost: finalUrl.hostname.replace(/^www\./, ''),
          options: [
            {
              url: finalUrl.toString(),
              format,
              label: 'Original Video',
              sizeBytes: Number.isFinite(sizeBytes) && (sizeBytes ?? 0) > 0 ? sizeBytes : undefined,
            },
          ],
        };
        res.json(result);
        return;
      }

      // HTML page parsing (TikTok, Facebook, Instagram, generic pages)
      const html = await readBodyWithLimit(response, MAX_HTML_BYTES);

      if (finalUrl.hostname.toLowerCase().includes('tiktok.com')) {
        const ttResult = extractTikTokFromHtml(html, finalUrl);
        if (ttResult) {
          res.json(ttResult);
          return;
        }
      }

      let resolvedUrl = finalUrl;
      let extracted = extractVideoCandidatesFromHtml(html, finalUrl);

      // Follow og:url or canonical link once (common for Facebook /share/ links returning 200 OK)
      if (!extracted.options.length) {
        const canonicalRaw =
          extractMetaContent(html, 'property', 'og:url') ??
          html.match(/<link[^>]*rel=["']canonical["'][^>]*href=["']([^"']+)["']/i)?.[1] ??
          null;
        const canonicalCandidate = resolveCandidate(canonicalRaw, finalUrl);
        if (canonicalCandidate && canonicalCandidate !== finalUrl.toString()) {
          try {
            const safeCanonical = await validateExternalUrl(canonicalCandidate);
            const retry = await fetchWithSafeRedirects(safeCanonical.toString(), {
              headers: {
                ...browserHeaders,
                Referer: finalUrl.toString(),
              },
            });
            if (retry.response.ok) {
              const retryHtml = await readBodyWithLimit(retry.response, MAX_HTML_BYTES);
              const retryExtracted = extractVideoCandidatesFromHtml(retryHtml, retry.finalUrl);
              if (retryExtracted.options.length > 0) {
                resolvedUrl = retry.finalUrl;
                extracted = retryExtracted;
              }
            } else {
              await retry.response.body?.cancel().catch(() => {});
            }
          } catch {
            // Keep original extraction result
          }
        }
      }

      // Facebook mobile fallback when desktop HTML yields no direct video streams
      const hostLower = resolvedUrl.hostname.toLowerCase();
      if (!extracted.options.length && (hostLower.includes('facebook.com') || hostLower.includes('fb.watch'))) {
        try {
          const mobileUrl = new URL(resolvedUrl.toString());
          if (mobileUrl.hostname.toLowerCase().includes('facebook.com')) {
            mobileUrl.hostname = 'm.facebook.com';
          }
          const safeMobile = await validateExternalUrl(mobileUrl.toString());
          const mobileRetry = await fetchWithSafeRedirects(safeMobile.toString(), {
            headers: {
              ...browserHeaders,
              'User-Agent':
                'Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36',
            },
          });
          if (mobileRetry.response.ok) {
            const mobileHtml = await readBodyWithLimit(mobileRetry.response, MAX_HTML_BYTES);
            const mobileExtracted = extractVideoCandidatesFromHtml(mobileHtml, mobileRetry.finalUrl);
            if (mobileExtracted.options.length > 0) {
              resolvedUrl = mobileRetry.finalUrl;
              extracted = mobileExtracted;
            }
          } else {
            await mobileRetry.response.body?.cancel().catch(() => {});
          }
        } catch {
          // Keep original extraction result
        }
      }

      if (!extracted.options.length) {
        res.status(422).json({
          error: 'No downloadable video was found for this link.',
        });
        return;
      }

      const result: ProcessResult = {
        title: extracted.title,
        thumbnail: extracted.thumbnail,
        sourceHost: resolvedUrl.hostname.replace(/^www\./, ''),
        options: extracted.options,
      };
      res.json(result);
    } catch (err) {
      const code = err instanceof Error ? err.message : 'UNKNOWN';
      res.status(400).json({error: getFriendlyErrorMessage(code)});
    }
  });

  app.get('/api/download', async (req: Request, res: Response) => {
    const rawUrl = typeof req.query.url === 'string' ? req.query.url.trim() : '';
    const rawAudioUrl = typeof req.query.audioUrl === 'string' ? req.query.audioUrl.trim() : '';
    const rawKind = req.query.kind === 'audio' ? 'audio' : 'video';
    const rawTargetFormat =
      typeof req.query.targetFormat === 'string' ? req.query.targetFormat.trim().toLowerCase() : '';
    const rawTargetHeight =
      typeof req.query.targetHeight === 'string' ? Number.parseInt(req.query.targetHeight, 10) : 0;
    const rawAudioBitrate =
      typeof req.query.audioBitrate === 'string' ? Number.parseInt(req.query.audioBitrate, 10) : 192;
    const rawName = typeof req.query.name === 'string' ? req.query.name.trim() : 'video';
    const rawReferer = typeof req.query.referer === 'string' ? req.query.referer.trim() : '';

    if (!rawUrl || rawUrl.length > 2048) {
      res.status(400).json({error: getFriendlyErrorMessage('INVALID_URL')});
      return;
    }

    const allowedHeights = new Set([2160, 1440, 1080, 720, 480, 360, 240]);
    const validTargetHeight = allowedHeights.has(rawTargetHeight) ? rawTargetHeight : 0;
    const validBitrate = [128, 192, 320].includes(rawAudioBitrate) ? rawAudioBitrate : 192;

    let safeReferer: string | undefined;
    if (rawReferer) {
      try {
        const refUrl = new URL(rawReferer);
        if (refUrl.protocol === 'http:' || refUrl.protocol === 'https:') {
          safeReferer = refUrl.origin + '/';
        }
      } catch {
        // Ignore malformed referer
      }
    }

    const needsFfmpegAudioConvert =
      rawKind === 'audio' && (rawTargetFormat === 'mp3' || rawTargetFormat === 'm4a');
    const needsFfmpegVideoScale = rawKind === 'video' && validTargetHeight > 0;
    const needsFfmpegMux = Boolean(rawAudioUrl && rawKind === 'video');

    if (needsFfmpegAudioConvert || needsFfmpegVideoScale || needsFfmpegMux) {
      let tempDir: string | null = null;
      try {
        const safeVideoUrl = await validateExternalUrl(rawUrl);
        const safeAudioUrl = needsFfmpegMux ? await validateExternalUrl(rawAudioUrl) : null;

        tempDir = await fs.mkdtemp(path.join(os.tmpdir(), 'linkdrop-'));
        const outExt = needsFfmpegAudioConvert
          ? rawTargetFormat === 'mp3'
            ? 'mp3'
            : 'm4a'
          : 'mp4';
        const outMime =
          outExt === 'mp3' ? 'audio/mpeg' : outExt === 'm4a' ? 'audio/mp4' : 'video/mp4';
        const outputPath = path.join(tempDir, `out-${crypto.randomUUID()}.${outExt}`);

        const ffmpegArgs: string[] = ['-y', '-loglevel', 'error'];
        if (safeReferer) {
          ffmpegArgs.push('-headers', `Referer: ${safeReferer}\r\n`);
        }
        ffmpegArgs.push('-i', safeVideoUrl.toString());

        if (safeAudioUrl) {
          if (safeReferer) {
            ffmpegArgs.push('-headers', `Referer: ${safeReferer}\r\n`);
          }
          ffmpegArgs.push('-i', safeAudioUrl.toString());
        }

        if (needsFfmpegAudioConvert) {
          ffmpegArgs.push('-vn');
          if (outExt === 'mp3') {
            ffmpegArgs.push('-c:a', 'libmp3lame', '-b:a', `${validBitrate}k`, '-f', 'mp3');
          } else {
            ffmpegArgs.push('-c:a', 'aac', '-b:a', `${validBitrate}k`, '-f', 'ipod');
          }
        } else {
          if (safeAudioUrl) {
            ffmpegArgs.push('-map', '0:v:0', '-map', '1:a:0');
          }
          if (needsFfmpegVideoScale) {
            ffmpegArgs.push(
              '-vf',
              `scale=-2:${validTargetHeight}`,
              '-c:v',
              'libx264',
              '-preset',
              'veryfast',
              '-crf',
              '23',
            );
          } else {
            ffmpegArgs.push('-c:v', 'copy');
          }
          ffmpegArgs.push('-c:a', 'aac', '-movflags', '+faststart', '-f', 'mp4');
        }
        ffmpegArgs.push(outputPath);

        await new Promise<void>((resolve, reject) => {
          const proc = spawn('ffmpeg', ffmpegArgs, {stdio: 'ignore'});

          const timer = setTimeout(() => {
            proc.kill('SIGKILL');
            reject(new Error('TIMEOUT'));
          }, 120_000);

          proc.on('error', (err) => {
            clearTimeout(timer);
            reject(err);
          });
          proc.on('close', (code) => {
            clearTimeout(timer);
            if (code === 0) resolve();
            else reject(new Error('MUX_FAILED'));
          });
        });

        const stat = await fs.stat(outputPath);
        if (stat.size < 1024) {
          throw new Error('MUX_FAILED');
        }

        const fullSafeName = sanitizeFilename(rawName, outExt);
        const asciiBase =
          rawName
            .replace(/[^a-zA-Z0-9\s_-]/g, '')
            .replace(/\s+/g, '_')
            .trim()
            .slice(0, 60) || `media_${Date.now()}`;
        const encodedFilename = encodeURIComponent(fullSafeName);

        res.setHeader('X-Content-Type-Options', 'nosniff');
        res.setHeader('Content-Type', outMime);
        res.setHeader('Content-Length', String(stat.size));
        res.setHeader(
          'Content-Disposition',
          `attachment; filename="${asciiBase}.${outExt}"; filename*=UTF-8''${encodedFilename}`,
        );

        const fh = await fs.open(outputPath, 'r');
        const readStream = fh.createReadStream();
        const cleanup = () => {
          void fh.close().catch(() => {});
          if (tempDir) {
            void fs.rm(tempDir, {recursive: true, force: true}).catch(() => {});
            tempDir = null;
          }
        };
        readStream.on('close', cleanup);
        readStream.on('error', cleanup);
        res.on('close', cleanup);
        readStream.pipe(res);
        return;
      } catch {
        if (tempDir) {
          await fs.rm(tempDir, {recursive: true, force: true}).catch(() => {});
        }
        // If explicit transcode/audio extraction failed, report error clearly
        if (needsFfmpegAudioConvert || needsFfmpegVideoScale) {
          if (!res.headersSent) {
            res.status(422).json({
              error: 'Format conversion failed. Try downloading the original format.',
            });
          }
          return;
        }
      }
    }

    try {
      const requestHeaders: Record<string, string> = {
        Accept: rawKind === 'audio' ? 'audio/*,*/*;q=0.5' : 'video/mp4,video/webm,video/*;q=0.9,*/*;q=0.5',
        'Sec-Fetch-Dest': rawKind === 'audio' ? 'audio' : 'video',
        'Sec-Fetch-Mode': 'no-cors',
        'Sec-Fetch-Site': 'cross-site',
      };
      if (safeReferer) {
        requestHeaders.Referer = safeReferer;
      }

      const {response, finalUrl} = await fetchWithSafeRedirects(rawUrl, {
        timeoutMs: DOWNLOAD_TIMEOUT_MS,
        headers: requestHeaders,
      });

      if (!response.ok || !response.body) {
        await response.body?.cancel().catch(() => {});
        res.status(422).json({error: getFriendlyErrorMessage(response.status === 403 ? 'FORBIDDEN' : 'UNREACHABLE')});
        return;
      }

      const rawContentType = (response.headers.get('content-type') || '').toLowerCase();
      if (
        rawContentType.startsWith('text/') ||
        rawContentType.includes('application/json') ||
        rawContentType.includes('application/xml') ||
        rawContentType.includes('mpegurl') ||
        rawContentType.startsWith('image/')
      ) {
        await response.body.cancel().catch(() => {});
        res.status(422).json({error: 'No direct video file was found at this link. Try another link.'});
        return;
      }

      const reader = response.body.getReader();
      const firstRead = await reader.read();
      if (firstRead.done || !firstRead.value || firstRead.value.byteLength === 0) {
        await reader.cancel().catch(() => {});
        res.status(422).json({error: 'The video file is empty or unavailable.'});
        return;
      }

      const firstChunk = Buffer.from(firstRead.value);
      const headText = firstChunk.subarray(0, 64).toString('utf8').trimStart().toLowerCase();
      const looksLikeErrorPayload =
        headText.startsWith('<!doctype') ||
        headText.startsWith('<html') ||
        headText.startsWith('<?xml') ||
        headText.startsWith('#extm3u') ||
        (headText.startsWith('{') && headText.includes('"error'));

      if (looksLikeErrorPayload) {
        await reader.cancel().catch(() => {});
        res.status(422).json({error: 'Could not download a valid video file from this link.'});
        return;
      }

      // Sniff video container format from magic bytes for proper Gallery indexing
      const isMp4OrMov =
        firstChunk.length >= 12 && firstChunk.subarray(4, 8).toString('ascii') === 'ftyp';
      const isWebm =
        firstChunk.length >= 4 &&
        firstChunk[0] === 0x1a &&
        firstChunk[1] === 0x45 &&
        firstChunk[2] === 0xdf &&
        firstChunk[3] === 0xa3;

      let format = inferFormat(finalUrl.toString(), rawContentType);
      let mimeType = rawKind === 'audio' ? 'audio/mp4' : 'video/mp4';

      if (rawKind === 'audio') {
        if (isWebm || rawContentType.includes('webm')) {
          format = 'WEBM';
          mimeType = 'audio/webm';
        } else {
          format = 'M4A';
          mimeType = 'audio/mp4';
        }
      } else if (isWebm || format === 'WEBM' || rawContentType.includes('webm')) {
        format = 'WEBM';
        mimeType = 'video/webm';
      } else if (rawContentType.includes('quicktime') || format === 'MOV') {
        format = 'MOV';
        mimeType = 'video/quicktime';
      } else if (isMp4OrMov || format === 'MP4' || format === 'M4V' || rawContentType.includes('mp4')) {
        format = 'MP4';
        mimeType = 'video/mp4';
      } else {
        format = 'MP4';
        mimeType = 'video/mp4';
      }

      const ext = format.toLowerCase();
      const fullSafeName = sanitizeFilename(rawName, ext);
      const asciiBase =
        rawName
          .replace(/[^a-zA-Z0-9\s_-]/g, '')
          .replace(/\s+/g, '_')
          .trim()
          .slice(0, 60) || `video_${Date.now()}`;
      const asciiFilename = `${asciiBase}.${ext}`;
      const encodedFilename = encodeURIComponent(fullSafeName);
      const contentLength = response.headers.get('content-length');

      res.setHeader('X-Content-Type-Options', 'nosniff');
      res.setHeader('Content-Type', mimeType);
      res.setHeader(
        'Content-Disposition',
        `attachment; filename="${asciiFilename}"; filename*=UTF-8''${encodedFilename}`,
      );
      if (contentLength && /^\d+$/.test(contentLength)) {
        res.setHeader('Content-Length', contentLength);
      }

      let clientClosed = false;
      req.on('close', () => {
        clientClosed = true;
        void reader.cancel().catch(() => {});
      });

      res.write(firstChunk);

      while (!clientClosed) {
        const {done, value} = await reader.read();
        if (done) break;
        if (value && !res.writableEnded) {
          const canContinue = res.write(Buffer.from(value));
          if (!canContinue) {
            await new Promise<void>((resolve) => res.once('drain', resolve));
          }
        }
      }

      if (!res.writableEnded) {
        res.end();
      }
    } catch (err) {
      const code = err instanceof Error ? err.message : 'UNKNOWN';
      if (!res.headersSent) {
        res.status(400).json({error: getFriendlyErrorMessage(code)});
      } else if (!res.writableEnded) {
        res.end();
      }
    }
  });

  if (process.env.NODE_ENV !== 'production') {
    const vitePromise = import('vite').then(({createServer: createViteServer}) =>
      createViteServer({
        server: {
          middlewareMode: true,
          allowedHosts: true,
          hmr: process.env.DISABLE_HMR !== 'true',
          watch: process.env.DISABLE_HMR === 'true' ? null : {},
        },
        appType: 'spa',
      }),
    );

    app.use(async (req, res, next) => {
      try {
        const vite = await vitePromise;
        vite.middlewares(req, res, next);
      } catch (err) {
        next(err);
      }
    });

    app.listen(PORT, '0.0.0.0', () => {
      console.log(`Server listening on http://localhost:${PORT}`);
    });

    await vitePromise;
  } else {
    const distPath = path.resolve(__dirname, 'dist');
    app.use(express.static(distPath));
    app.get('*', (_req, res) => {
      res.sendFile(path.join(distPath, 'index.html'));
    });

    app.listen(PORT, '0.0.0.0', () => {
      console.log(`Server listening on http://localhost:${PORT}`);
    });
  }
}

startServer().catch((err) => {
  console.error('Failed to start server:', err);
  process.exit(1);
});
