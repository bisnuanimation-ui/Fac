import {useEffect, useRef, useState, type FormEvent} from 'react';
import {
  ArrowDown,
  Bell,
  Check,
  ClipboardPaste,
  ExternalLink,
  Film,
  FolderDown,
  Link2,
  Loader2,
  Music,
  X,
} from 'lucide-react';
import {
  DEFAULT_REMOTE_SETTINGS,
  fetchAppRemoteSettings,
  type AppRemoteSettings,
} from './remoteConfig';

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

interface HistoryItem {
  id: string;
  title: string;
  filename: string;
  format: string;
  kind: 'video' | 'audio';
  sourceHost: string;
  sizeBytes?: number;
  timestamp: number;
}

const APP_LOGO_SRC = '/app-logo.jpg';
const PERMISSIONS_STORAGE_KEY = 'local_downloader_permissions_v1';
const HISTORY_STORAGE_KEY = 'local_downloader_history_v1';

function loadLocalHistory(): HistoryItem[] {
  try {
    const raw = window.localStorage.getItem(HISTORY_STORAGE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw) as unknown;
    return Array.isArray(parsed) ? (parsed as HistoryItem[]) : [];
  } catch {
    return [];
  }
}

function saveLocalHistory(items: HistoryItem[]) {
  try {
    window.localStorage.setItem(HISTORY_STORAGE_KEY, JSON.stringify(items.slice(0, 100)));
  } catch {
    // Ignore storage quota issues
  }
}

function FacebookIcon({className = 'w-5 h-5'}: {className?: string}) {
  return (
    <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true" className={className}>
      <path d="M22 12.06C22 6.5 17.52 2 12 2S2 6.5 2 12.06c0 5.02 3.66 9.18 8.44 9.94v-7.03H7.9v-2.91h2.54V9.84c0-2.52 1.49-3.91 3.78-3.91 1.09 0 2.24.2 2.24.2v2.47h-1.26c-1.24 0-1.63.78-1.63 1.57v1.89h2.78l-.45 2.91h-2.33V22c4.78-.76 8.44-4.92 8.44-9.94Z" />
    </svg>
  );
}

function TelegramIcon({className = 'w-5 h-5'}: {className?: string}) {
  return (
    <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true" className={className}>
      <path d="M21.94 4.62c.25-1.1-.45-1.56-1.36-1.21L3.1 10.17c-1.19.47-1.17 1.14-.22 1.43l4.48 1.4 10.4-6.56c.49-.3.94-.13.57.19L9.9 14.23l-.33 4.63c.47 0 .68-.22.95-.47l2.27-2.2 4.72 3.49c.87.48 1.49.23 1.7-.8l3.08-14.26h-.35Z" />
    </svg>
  );
}

function formatBytes(bytes?: number): string | null {
  if (!bytes || !Number.isFinite(bytes) || bytes <= 0) return null;
  const units = ['B', 'KB', 'MB', 'GB'];
  let value = bytes;
  let unitIndex = 0;
  while (value >= 1024 && unitIndex < units.length - 1) {
    value /= 1024;
    unitIndex += 1;
  }
  return `${value >= 10 || unitIndex === 0 ? value.toFixed(0) : value.toFixed(1)} ${units[unitIndex]}`;
}

function cleanUrlInput(raw: string): string {
  const trimmed = raw.trim();
  const embedded = trimmed.match(/https?:\/\/[^\s"'<>]+/i);
  if (embedded?.[0]) {
    return embedded[0].replace(/[),.;]+$/, '');
  }
  return trimmed;
}

async function sendSilentDownloadNotification(title: string) {
  try {
    if (typeof Notification === 'undefined' || Notification.permission !== 'granted') return;
    if ('serviceWorker' in navigator) {
      const reg = await navigator.serviceWorker.ready;
      await reg.showNotification('Download complete', {
        body: title || 'Saved to your device.',
        icon: APP_LOGO_SRC,
        badge: APP_LOGO_SRC,
        silent: true,
      });
    } else {
      new Notification('Download complete', {
        body: title || 'Saved to your device.',
        icon: APP_LOGO_SRC,
        silent: true,
      });
    }
  } catch {
    // Ignore notification errors in restricted browsers
  }
}

export default function App() {
  const inputRef = useRef<HTMLInputElement>(null);
  const [activeSection, setActiveSection] = useState<'downloader' | 'history' | 'community'>('downloader');
  const [historyItems, setHistoryItems] = useState<HistoryItem[]>(() =>
    typeof window !== 'undefined' ? loadLocalHistory() : [],
  );
  const [remoteSettings, setRemoteSettings] = useState<AppRemoteSettings>(DEFAULT_REMOTE_SETTINGS);
  const [url, setUrl] = useState('');
  const [loading, setLoading] = useState(false);
  const [sheetOpen, setSheetOpen] = useState(false);
  const [openedFromShare, setOpenedFromShare] = useState(false);
  const [sheetError, setSheetError] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<ProcessResult | null>(null);
  const [selectedIndex, setSelectedIndex] = useState(0);
  const [downloadMode, setDownloadMode] = useState<'video' | 'audio'>('video');
  const [customHeight, setCustomHeight] = useState<number>(DEFAULT_REMOTE_SETTINGS.defaultVideoQuality);
  const [audioPreset, setAudioPreset] = useState<'mp3-320' | 'mp3-192' | 'mp3-128' | 'm4a'>('mp3-192');
  const [thumbFailed, setThumbFailed] = useState(false);
  const [downloading, setDownloading] = useState(false);
  const [savedVideoFile, setSavedVideoFile] = useState<File | null>(null);
  const [showSavedSheet, setShowSavedSheet] = useState(false);

  // First-launch permission sheet
  const [showPermissions, setShowPermissions] = useState(false);
  const [requestingPermissions, setRequestingPermissions] = useState(false);

  const selectedOption = result?.options[selectedIndex] ?? null;

  async function processLink(
    targetUrl: string,
    opts?: {fromShare?: boolean; defaultQuality?: number},
  ) {
    const cleaned = cleanUrlInput(targetUrl);
    if (!cleaned || !/^https?:\/\//i.test(cleaned)) {
      setError('Paste a valid http/https video link first.');
      setSheetOpen(false);
      inputRef.current?.focus();
      return;
    }

    const fromShare = Boolean(opts?.fromShare);
    const defaultQuality = opts?.defaultQuality ?? remoteSettings.defaultVideoQuality;

    setOpenedFromShare(fromShare);
    setLoading(true);
    setError(null);
    setSheetError(null);
    setResult(null);
    setSheetOpen(true);
    setSelectedIndex(0);
    setDownloadMode('video');
    setCustomHeight(defaultQuality);
    setThumbFailed(false);
    setSavedVideoFile(null);
    setShowSavedSheet(false);

    try {
      const response = await fetch('/api/process', {
        method: 'POST',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify({url: cleaned}),
      });

      const payload = (await response.json().catch(() => null)) as
        | (ProcessResult & {error?: undefined})
        | {error?: string}
        | null;

      if (!response.ok || !payload || !('options' in payload) || !payload.options?.length) {
        const msg =
          payload && 'error' in payload && payload.error
            ? payload.error
            : 'No downloadable video was found for this link.';
        setSheetError(msg);
        setError(msg);
        return;
      }

      setResult(payload);
    } catch {
      const msg = 'Connection error. Please try again.';
      setSheetError(msg);
      setError(msg);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    let active = true;
    const params = new URLSearchParams(window.location.search);
    const sharedRaw = params.get('url') || params.get('text') || params.get('title') || '';
    const sharedUrl = sharedRaw ? cleanUrlInput(sharedRaw) : '';
    const hasValidSharedUrl = Boolean(sharedUrl && /^https?:\/\//i.test(sharedUrl));

    if (hasValidSharedUrl) {
      setUrl(sharedUrl);
      setActiveSection('downloader');
      window.history.replaceState({}, '', '/');
      void processLink(sharedUrl, {fromShare: true});
    } else {
      try {
        const done = window.localStorage.getItem(PERMISSIONS_STORAGE_KEY);
        if (!done) {
          setShowPermissions(true);
        }
      } catch {
        // Ignore storage access errors
      }
    }

    void fetchAppRemoteSettings().then((settings) => {
      if (!active) return;
      setRemoteSettings(settings);
      setCustomHeight((prev) => (prev === 0 ? settings.defaultVideoQuality : prev));
      if (!settings.enableAudioTab) {
        setDownloadMode('video');
      }
      if (!settings.showCommunitySection) {
        setActiveSection('downloader');
      }
    });

    return () => {
      active = false;
    };
  }, []);

  async function handleGrantPermissions() {
    setRequestingPermissions(true);
    try {
      if (navigator.storage && typeof navigator.storage.persist === 'function') {
        await navigator.storage.persist().catch(() => false);
      }
      if (typeof Notification !== 'undefined' && Notification.permission === 'default') {
        await Notification.requestPermission().catch(() => 'default');
      }
      if (navigator.permissions && typeof navigator.permissions.query === 'function') {
        await navigator.permissions
          .query({name: 'clipboard-read' as PermissionName})
          .catch(() => null);
      }
    } finally {
      try {
        window.localStorage.setItem(PERMISSIONS_STORAGE_KEY, '1');
      } catch {
        // Ignore
      }
      setRequestingPermissions(false);
      setShowPermissions(false);
      window.setTimeout(() => inputRef.current?.focus(), 100);
    }
  }

  function handleSkipPermissions() {
    try {
      window.localStorage.setItem(PERMISSIONS_STORAGE_KEY, '1');
    } catch {
      // Ignore
    }
    setShowPermissions(false);
  }

  function handleSubmit(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    void processLink(url);
  }

  async function handlePaste() {
    setError(null);
    try {
      const text = await navigator.clipboard.readText();
      if (text && text.trim()) {
        const cleaned = cleanUrlInput(text);
        setUrl(cleaned);
        setResult(null);
        setShowSavedSheet(false);
      }
    } catch {
      // Clipboard blocked; focus input for manual paste
    } finally {
      inputRef.current?.focus();
    }
  }

  function handleClear() {
    setUrl('');
    setError(null);
    setResult(null);
    setSelectedIndex(0);
    setThumbFailed(false);
    setDownloading(false);
    setSavedVideoFile(null);
    setShowSavedSheet(false);
    inputRef.current?.focus();
  }

  async function handleSaveMedia() {
    if (!result || !selectedOption || downloading) return;
    setError(null);
    setDownloading(true);

    try {
      const isAudio = downloadMode === 'audio' || selectedOption.kind === 'audio';
      const params = new URLSearchParams({
        url: selectedOption.url,
        name: result.title || (isAudio ? 'audio' : 'video'),
        kind: isAudio ? 'audio' : 'video',
      });

      if (isAudio) {
        if (audioPreset === 'm4a') {
          params.set('targetFormat', 'm4a');
          params.set('audioBitrate', '192');
        } else {
          const bitrate = audioPreset.split('-')[1] || '192';
          params.set('targetFormat', 'mp3');
          params.set('audioBitrate', bitrate);
        }
      } else {
        if (selectedOption.audioUrl) {
          params.set('audioUrl', selectedOption.audioUrl);
        }
        if (customHeight > 0) {
          params.set('targetHeight', String(customHeight));
        }
      }

      if (result.sourceHost) {
        params.set('referer', `https://${result.sourceHost}/`);
      }

      const response = await fetch(`/api/download?${params.toString()}`);
      const contentType = (response.headers.get('content-type') || '').toLowerCase();

      const validMediaType = isAudio
        ? contentType.startsWith('audio/')
        : contentType.startsWith('video/');

      if (!response.ok || !validMediaType) {
        let message = isAudio
          ? 'Could not download audio from this link.'
          : 'Could not download video from this link.';
        try {
          const errJson = (await response.json()) as {error?: string};
          if (errJson?.error) message = errJson.error;
        } catch {
          // Use fallback
        }
        setResult(null);
        setError(message);
        return;
      }

      const blob = await response.blob();
      if (!blob || blob.size < 1024) {
        setResult(null);
        setError('Invalid media file received. Please try another link.');
        return;
      }

      const ext = isAudio
        ? contentType.includes('mpeg') || audioPreset.startsWith('mp3')
          ? 'mp3'
          : contentType.includes('webm')
            ? 'webm'
            : 'm4a'
        : contentType.includes('webm')
          ? 'webm'
          : contentType.includes('quicktime')
            ? 'mov'
            : 'mp4';

      const safeBase =
        (result.title || '')
          .replace(/[^a-zA-Z0-9\s_-]/g, '')
          .replace(/\s+/g, '_')
          .trim()
          .slice(0, 60) || `media_${Date.now()}`;
      const filename = `${safeBase}.${ext}`;
      const mediaFile = new File([blob], filename, {type: contentType});

      setSavedVideoFile(mediaFile);

      const objectUrl = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = objectUrl;
      link.download = filename;
      document.body.appendChild(link);
      link.click();
      link.remove();
      window.setTimeout(() => URL.revokeObjectURL(objectUrl), 15_000);

      void sendSilentDownloadNotification(result.title);

      const newEntry: HistoryItem = {
        id: `${Date.now()}_${Math.random().toString(36).slice(2, 7)}`,
        title: result.title || filename,
        filename,
        format: isAudio
          ? audioPreset === 'm4a'
            ? 'M4A'
            : 'MP3'
          : customHeight > 0
            ? `${customHeight}p ${ext.toUpperCase()}`
            : ext.toUpperCase(),
        kind: isAudio ? 'audio' : 'video',
        sourceHost: result.sourceHost || '',
        sizeBytes: blob.size,
        timestamp: Date.now(),
      };
      setHistoryItems((prev) => {
        const next = [newEntry, ...prev].slice(0, 100);
        saveLocalHistory(next);
        return next;
      });

      setResult(null);
      setSheetOpen(false);
      setShowSavedSheet(true);
    } catch {
      setResult(null);
      setSheetError('Download failed. Please try again.');
      setError('Download failed. Please try again.');
    } finally {
      setDownloading(false);
    }
  }

  async function handleShareToGallery() {
    if (savedVideoFile && navigator.canShare && navigator.canShare({files: [savedVideoFile]})) {
      try {
        await navigator.share({
          files: [savedVideoFile],
          title: 'Media',
        });
      } catch {
        // Dismissed by user
      }
    }
    setShowSavedSheet(false);
  }

  const canShareToGallery =
    savedVideoFile !== null &&
    typeof navigator !== 'undefined' &&
    typeof navigator.canShare === 'function' &&
    navigator.canShare({files: [savedVideoFile]});

  return (
    <div className="min-h-[100dvh] w-full flex flex-col bg-[#F7F7F5] text-[#111111]">
      {/* Top Bar: App Identity & Direct Social Icon Shortcuts */}
      <header className="w-full max-w-[560px] mx-auto px-5 pt-5 pb-2 flex items-center justify-between gap-3">
        <button
          type="button"
          onClick={() => setActiveSection('downloader')}
          className="flex items-center gap-2.5 text-left cursor-pointer"
        >
          <img
            src={APP_LOGO_SRC}
            alt="local downloader"
            className="w-9 h-9 rounded-xl object-cover bg-black border border-[#E6E6E2]"
          />
          <span className="text-[16px] font-semibold tracking-[-0.01em] text-[#111111]">
            local downloader
          </span>
        </button>

        {/* Facebook & Telegram Quick Icons */}
        {remoteSettings.showCommunitySection && (
          <div className="flex items-center gap-2">
            <a
              href={remoteSettings.facebookUrl}
              target="_blank"
              rel="noopener noreferrer"
              aria-label="Open Facebook"
              title="Facebook"
              className="w-9 h-9 rounded-full bg-white border border-[#E5E5E0] flex items-center justify-center text-[#1877F2] hover:bg-[#F0F4FF] transition-colors"
            >
              <FacebookIcon className="w-[18px] h-[18px]" />
            </a>
            <a
              href={remoteSettings.telegramUrl}
              target="_blank"
              rel="noopener noreferrer"
              aria-label="Open Telegram"
              title="Telegram"
              className="w-9 h-9 rounded-full bg-white border border-[#E5E5E0] flex items-center justify-center text-[#229ED9] hover:bg-[#EFF8FC] transition-colors"
            >
              <TelegramIcon className="w-[18px] h-[18px]" />
            </a>
          </div>
        )}
      </header>

      {/* Section Switcher: Downloader | History | Community */}
      <nav
        aria-label="Sections"
        className="w-full max-w-[560px] mx-auto px-5 pt-2"
      >
        <div
          className={`grid gap-1 p-1 rounded-xl bg-[#ECECE8] ${
            remoteSettings.showCommunitySection ? 'grid-cols-3' : 'grid-cols-2'
          }`}
        >
          <button
            type="button"
            onClick={() => setActiveSection('downloader')}
            className={`min-h-[38px] rounded-lg text-[14px] font-medium transition-colors cursor-pointer ${
              activeSection === 'downloader'
                ? 'bg-white text-[#111111] shadow-[0_1px_2px_rgba(0,0,0,0.06)]'
                : 'text-[#5C5C58] hover:text-[#111111]'
            }`}
          >
            Downloader
          </button>
          <button
            type="button"
            onClick={() => setActiveSection('history')}
            className={`min-h-[38px] rounded-lg text-[14px] font-medium transition-colors cursor-pointer tabular-nums ${
              activeSection === 'history'
                ? 'bg-white text-[#111111] shadow-[0_1px_2px_rgba(0,0,0,0.06)]'
                : 'text-[#5C5C58] hover:text-[#111111]'
            }`}
          >
            History ({historyItems.length})
          </button>
          {remoteSettings.showCommunitySection && (
            <button
              type="button"
              onClick={() => setActiveSection('community')}
              className={`min-h-[38px] rounded-lg text-[14px] font-medium transition-colors cursor-pointer ${
                activeSection === 'community'
                  ? 'bg-white text-[#111111] shadow-[0_1px_2px_rgba(0,0,0,0.06)]'
                  : 'text-[#5C5C58] hover:text-[#111111]'
              }`}
            >
              Community
            </button>
          )}
        </div>
      </nav>

      {/* Main Content */}
      <main className="flex-1 w-full max-w-[560px] mx-auto px-5 py-10 flex flex-col justify-center">
        {activeSection === 'downloader' ? (
          <section className="w-full flex flex-col items-center">
            <h1 className="text-[28px] sm:text-[32px] font-semibold tracking-[-0.02em] text-[#111111] mb-2 text-center">
              Video Downloader
            </h1>
            <p className="text-[14px] text-[#666662] mb-7 text-center">
              {remoteSettings.appNoticeMessage ||
                'Paste or share a video link to pick a quality and save it to your phone.'}
            </p>

            <form onSubmit={handleSubmit} className="w-full" noValidate>
              <div className="w-full bg-white rounded-2xl border border-[#E4E4DF] p-2 flex flex-col sm:flex-row items-stretch sm:items-center gap-2 focus-within:border-[#111111] transition-colors">
                <div className="flex-1 min-w-0 flex items-center gap-1 pl-3 pr-1">
                  <input
                    ref={inputRef}
                    type="text"
                    inputMode="url"
                    autoComplete="off"
                    autoCapitalize="none"
                    spellCheck={false}
                    value={url}
                    onChange={(e) => {
                      setUrl(e.target.value);
                      if (error) setError(null);
                      if (result) setResult(null);
                    }}
                    placeholder="Paste video URL here"
                    aria-label="Video URL"
                    className="w-full min-w-0 min-h-[46px] bg-transparent text-[15px] text-[#111111] placeholder:text-[#8C8C88] focus:outline-none"
                  />

                  {url ? (
                    <button
                      type="button"
                      onClick={handleClear}
                      aria-label="Clear link"
                      className="min-h-[42px] min-w-[42px] flex items-center justify-center rounded-xl text-[#666662] hover:text-[#111111] hover:bg-[#F3F3F0] transition-colors shrink-0 cursor-pointer"
                    >
                      <X className="w-4 h-4" />
                    </button>
                  ) : (
                    <button
                      type="button"
                      onClick={() => void handlePaste()}
                      className="min-h-[42px] px-3 flex items-center gap-1.5 rounded-xl text-[14px] font-medium text-[#3F3F3B] hover:text-[#111111] hover:bg-[#F3F3F0] transition-colors shrink-0 whitespace-nowrap cursor-pointer"
                    >
                      <ClipboardPaste className="w-4 h-4" />
                      <span>Paste</span>
                    </button>
                  )}
                </div>

                <button
                  type="submit"
                  disabled={loading}
                  className="min-h-[46px] px-6 rounded-xl bg-[#111111] text-white text-[15px] font-medium flex items-center justify-center gap-2 hover:bg-[#262626] disabled:opacity-60 disabled:cursor-not-allowed transition-colors shrink-0 whitespace-nowrap cursor-pointer"
                >
                  {loading ? (
                    <>
                      <Loader2 className="w-4 h-4 animate-spin" />
                      <span>Fetching...</span>
                    </>
                  ) : (
                    <>
                      <ArrowDown className="w-4 h-4" />
                      <span>Download</span>
                    </>
                  )}
                </button>
              </div>
            </form>

            {error && (
              <p
                role="alert"
                className="mt-4 text-[14px] text-[#B42318] text-center px-2"
              >
                {error}
              </p>
            )}
          </section>
        ) : activeSection === 'history' ? (
          <section className="w-full flex flex-col gap-3">
            <div className="flex items-center justify-between px-1">
              <div>
                <h2 className="text-[20px] font-semibold tracking-[-0.01em] text-[#111111]">
                  Local History
                </h2>
                <p className="text-[13px] text-[#666662] tabular-nums">
                  {historyItems.length} {historyItems.length === 1 ? 'download' : 'downloads'} saved on this device
                </p>
              </div>
              {historyItems.length > 0 && (
                <button
                  type="button"
                  onClick={() => {
                    setHistoryItems([]);
                    saveLocalHistory([]);
                  }}
                  className="min-h-[36px] px-3 rounded-lg text-[13px] font-medium text-[#B42318] hover:bg-[#FEF3F2] transition-colors cursor-pointer"
                >
                  Clear all
                </button>
              )}
            </div>

            {historyItems.length === 0 ? (
              <div className="w-full bg-white rounded-2xl border border-[#E4E4DF] p-8 text-center">
                <p className="text-[14px] text-[#666662]">No downloads yet.</p>
                <p className="mt-1 text-[12px] text-[#8C8C88]">
                  Videos and audio you save will appear here automatically.
                </p>
              </div>
            ) : (
              <div className="w-full bg-white rounded-2xl border border-[#E4E4DF] divide-y divide-[#F0F0EC] overflow-hidden max-h-[58vh] overflow-y-auto">
                {historyItems.map((item) => {
                  const sizeLabel = formatBytes(item.sizeBytes);
                  const dateLabel = new Date(item.timestamp).toLocaleString(undefined, {
                    month: 'short',
                    day: 'numeric',
                    hour: 'numeric',
                    minute: '2-digit',
                  });
                  return (
                    <div
                      key={item.id}
                      className="px-4 py-3.5 flex items-center gap-3"
                    >
                      <span className="w-10 h-10 rounded-xl bg-[#F4F4F1] text-[#111111] flex items-center justify-center shrink-0">
                        {item.kind === 'audio' ? (
                          <Music className="w-4 h-4" />
                        ) : (
                          <Film className="w-4 h-4" />
                        )}
                      </span>
                      <div className="min-w-0 flex-1">
                        <p className="text-[14px] font-medium text-[#111111] truncate">
                          {item.title}
                        </p>
                        <p className="mt-0.5 text-[12px] text-[#666662] truncate tabular-nums">
                          {item.format}
                          {sizeLabel ? ` · ${sizeLabel}` : ''}
                          {item.sourceHost ? ` · ${item.sourceHost}` : ''}
                          {` · ${dateLabel}`}
                        </p>
                      </div>
                    </div>
                  );
                })}
              </div>
            )}
          </section>
        ) : (
          <section className="w-full flex flex-col gap-4">
            {/* Top Social Icons Card */}
            <div className="w-full bg-white rounded-2xl border border-[#E4E4DF] p-5 flex flex-col items-center text-center">
              <div className="flex items-center gap-4 mb-4">
                <a
                  href={remoteSettings.facebookUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  aria-label="Visit Facebook page"
                  className="w-14 h-14 rounded-2xl bg-[#EEF4FF] text-[#1877F2] flex items-center justify-center hover:bg-[#E1ECFF] transition-colors"
                >
                  <FacebookIcon className="w-7 h-7" />
                </a>
                <a
                  href={remoteSettings.telegramUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  aria-label="Join Telegram channel"
                  className="w-14 h-14 rounded-2xl bg-[#EAF6FC] text-[#229ED9] flex items-center justify-center hover:bg-[#DAF0FA] transition-colors"
                >
                  <TelegramIcon className="w-7 h-7" />
                </a>
              </div>

              <h2 className="text-[22px] font-semibold tracking-[-0.01em] text-[#111111]">
                Follow &amp; Connect
              </h2>
              <p className="mt-1 text-[14px] text-[#666662] max-w-[340px]">
                Tap Facebook or Telegram below to get updates, APK builds, and support directly.
              </p>
            </div>

            {/* Direct Links List */}
            <div className="w-full bg-white rounded-2xl border border-[#E4E4DF] divide-y divide-[#F0F0EC] overflow-hidden">
              <a
                href={remoteSettings.facebookUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="w-full px-5 py-4 flex items-center justify-between gap-3 hover:bg-[#FAFAFA] transition-colors"
              >
                <div className="flex items-center gap-3.5 min-w-0">
                  <span className="w-11 h-11 rounded-xl bg-[#EEF4FF] text-[#1877F2] flex items-center justify-center shrink-0">
                    <FacebookIcon className="w-5 h-5" />
                  </span>
                  <div className="min-w-0">
                    <p className="text-[15px] font-medium text-[#111111]">Facebook</p>
                    <p className="text-[13px] text-[#666662] truncate">
                      Open official Facebook page
                    </p>
                  </div>
                </div>
                <ExternalLink className="w-4 h-4 text-[#8C8C88] shrink-0" />
              </a>

              <a
                href={remoteSettings.telegramUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="w-full px-5 py-4 flex items-center justify-between gap-3 hover:bg-[#FAFAFA] transition-colors"
              >
                <div className="flex items-center gap-3.5 min-w-0">
                  <span className="w-11 h-11 rounded-xl bg-[#EAF6FC] text-[#229ED9] flex items-center justify-center shrink-0">
                    <TelegramIcon className="w-5 h-5" />
                  </span>
                  <div className="min-w-0">
                    <p className="text-[15px] font-medium text-[#111111]">Telegram</p>
                    <p className="text-[13px] text-[#666662] truncate">
                      Join official Telegram channel
                    </p>
                  </div>
                </div>
                <ExternalLink className="w-4 h-4 text-[#8C8C88] shrink-0" />
              </a>
            </div>
          </section>
        )}
      </main>

      {/* First-Launch Permission Sheet (Phone Model Style, Quiet) */}
      {showPermissions && (
        <div className="fixed inset-0 z-50 flex items-end sm:items-center justify-center p-0 sm:p-4">
          <div
            onClick={handleSkipPermissions}
            className="absolute inset-0 bg-black/35"
          />
          <div
            role="dialog"
            aria-modal="true"
            aria-labelledby="perm-title"
            className="relative w-full sm:max-w-[400px] bg-white rounded-t-[28px] sm:rounded-[24px] p-6 pb-[max(1.5rem,env(safe-area-inset-bottom))] border border-[#ECECE8]"
          >
            <div className="w-9 h-1 bg-[#DEDED9] rounded-full mx-auto mb-5 sm:hidden" />

            <h2 id="perm-title" className="text-[19px] font-semibold text-[#111111]">
              App permissions
            </h2>
            <p className="mt-1 text-[14px] text-[#666662]">
              Allow these optional permissions for smoother saving and silent download alerts.
            </p>

            <div className="mt-5 divide-y divide-[#F1F1EE]">
              <div className="py-3 flex items-start gap-3.5">
                <div className="w-9 h-9 rounded-xl bg-[#F4F4F1] flex items-center justify-center shrink-0 text-[#111111]">
                  <FolderDown className="w-4 h-4" />
                </div>
                <div>
                  <p className="text-[14px] font-medium text-[#111111]">Files &amp; storage</p>
                  <p className="text-[12px] text-[#666662]">Save downloaded videos and audio to your device.</p>
                </div>
              </div>

              <div className="py-3 flex items-start gap-3.5">
                <div className="w-9 h-9 rounded-xl bg-[#F4F4F1] flex items-center justify-center shrink-0 text-[#111111]">
                  <Bell className="w-4 h-4" />
                </div>
                <div>
                  <p className="text-[14px] font-medium text-[#111111]">Silent notifications</p>
                  <p className="text-[12px] text-[#666662]">Show quiet download completion status with no sound.</p>
                </div>
              </div>

              <div className="py-3 flex items-start gap-3.5">
                <div className="w-9 h-9 rounded-xl bg-[#F4F4F1] flex items-center justify-center shrink-0 text-[#111111]">
                  <Link2 className="w-4 h-4" />
                </div>
                <div>
                  <p className="text-[14px] font-medium text-[#111111]">Share &amp; clipboard</p>
                  <p className="text-[12px] text-[#666662]">Paste links shared from other apps quickly.</p>
                </div>
              </div>
            </div>

            <div className="mt-6 flex items-center gap-2.5">
              <button
                type="button"
                onClick={handleSkipPermissions}
                className="min-h-[46px] px-4 rounded-xl text-[14px] font-medium text-[#5C5C58] hover:text-[#111111] hover:bg-[#F3F3F0] transition-colors cursor-pointer whitespace-nowrap"
              >
                Not now
              </button>
              <button
                type="button"
                disabled={requestingPermissions}
                onClick={() => void handleGrantPermissions()}
                className="flex-1 min-h-[46px] px-5 rounded-xl bg-[#111111] text-white text-[14px] font-medium flex items-center justify-center hover:bg-[#262626] disabled:opacity-60 transition-colors cursor-pointer whitespace-nowrap"
              >
                {requestingPermissions ? <Loader2 className="w-4 h-4 animate-spin" /> : 'Allow'}
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Snaptube-Style Compact Bottom Sheet (Opens Immediately on Share) */}
      {sheetOpen && (
        <div className="fixed inset-0 z-50 flex items-end sm:items-center justify-center p-0 sm:p-4">
          <div
            onClick={() => {
              if (!downloading) {
                setSheetOpen(false);
                setResult(null);
                setSheetError(null);
              }
            }}
            className="absolute inset-0 bg-black/35"
          />
          <section
            role="dialog"
            aria-modal="true"
            aria-label="Download options"
            className="relative w-full sm:max-w-[420px] bg-white rounded-t-[28px] sm:rounded-[24px] p-5 sm:p-6 pb-[max(1.5rem,env(safe-area-inset-bottom))] border border-[#ECECE8]"
          >
            {/* Mobile Sheet Handle */}
            <div className="w-9 h-1 bg-[#DEDED9] rounded-full mx-auto mb-4 sm:hidden" />

            <div className="flex items-center justify-between mb-4">
              <h2 className="text-[17px] font-semibold text-[#111111]">Download</h2>
              <button
                type="button"
                disabled={downloading}
                onClick={() => {
                  setSheetOpen(false);
                  setResult(null);
                  setSheetError(null);
                }}
                aria-label="Close"
                className="min-h-[36px] min-w-[36px] flex items-center justify-center rounded-full bg-[#F4F4F1] text-[#5C5C58] hover:text-[#111111] transition-colors cursor-pointer"
              >
                <X className="w-4 h-4" />
              </button>
            </div>

            {loading && !result ? (
              <div className="py-6 flex flex-col items-start gap-3">
                <p className="text-[13px] text-[#666662] break-all line-clamp-2 w-full bg-[#F7F7F5] border border-[#EFEFEB] rounded-xl px-3 py-2">
                  {url}
                </p>
                <div className="flex items-center gap-2.5 text-[14px] text-[#3F3F3B]">
                  <Loader2 className="w-4 h-4 animate-spin shrink-0" />
                  <span>Fetching available qualities...</span>
                </div>
              </div>
            ) : sheetError && !result ? (
              <div className="py-3 flex flex-col gap-4">
                <p role="alert" className="text-[14px] text-[#B42318]">
                  {sheetError}
                </p>
                <button
                  type="button"
                  onClick={() => {
                    setSheetOpen(false);
                    setSheetError(null);
                  }}
                  className="w-full min-h-[44px] rounded-xl bg-[#F3F3F0] text-[14px] font-medium text-[#111111] hover:bg-[#E9E9E4] transition-colors cursor-pointer"
                >
                  {openedFromShare ? 'Back to home' : 'Close'}
                </button>
              </div>
            ) : result && selectedOption ? (
              <>
            {/* Compact Media Preview Row */}
            <div className="flex items-center gap-3 p-2.5 rounded-2xl bg-[#F7F7F5] border border-[#EFEFEB]">
              <div className="w-16 h-12 rounded-xl bg-[#EAEAE5] overflow-hidden shrink-0 flex items-center justify-center">
                {result.thumbnail && !thumbFailed ? (
                  <img
                    src={result.thumbnail}
                    alt={result.title}
                    referrerPolicy="no-referrer"
                    onError={() => setThumbFailed(true)}
                    className="w-full h-full object-cover"
                  />
                ) : (
                  <Film className="w-4 h-4 text-[#8C8C88]" />
                )}
              </div>
              <div className="min-w-0 flex-1">
                <p className="text-[14px] font-medium text-[#111111] leading-snug line-clamp-1 break-words">
                  {result.title}
                </p>
                <p className="mt-0.5 text-[12px] text-[#666662] truncate">{result.sourceHost}</p>
              </div>
            </div>

            {/* Segmented Mode Control */}
            {remoteSettings.enableAudioTab && (
              <div className="mt-4 grid grid-cols-2 gap-1 p-1 bg-[#F2F2EE] rounded-xl">
                <button
                  type="button"
                  onClick={() => setDownloadMode('video')}
                  className={`min-h-[38px] rounded-lg text-[13px] font-medium flex items-center justify-center gap-1.5 transition-colors cursor-pointer ${
                    downloadMode === 'video'
                      ? 'bg-white text-[#111111] shadow-[0_1px_2px_rgba(0,0,0,0.06)]'
                      : 'text-[#5C5C58] hover:text-[#111111]'
                  }`}
                >
                  <Film className="w-4 h-4" />
                  <span>Video</span>
                </button>
                <button
                  type="button"
                  onClick={() => setDownloadMode('audio')}
                  className={`min-h-[38px] rounded-lg text-[13px] font-medium flex items-center justify-center gap-1.5 transition-colors cursor-pointer ${
                    downloadMode === 'audio'
                      ? 'bg-white text-[#111111] shadow-[0_1px_2px_rgba(0,0,0,0.06)]'
                      : 'text-[#5C5C58] hover:text-[#111111]'
                  }`}
                >
                  <Music className="w-4 h-4" />
                  <span>Audio</span>
                </button>
              </div>
            )}

            {downloadMode === 'video' ? (
              <div className="mt-3 max-h-[42vh] overflow-y-auto flex flex-col gap-3">
                {result.options.filter((o) => o.kind !== 'audio').length > 1 && (
                  <div className="rounded-2xl border border-[#EFEFEB] divide-y divide-[#F3F3F0] overflow-hidden">
                    {result.options
                      .map((opt, idx) => ({opt, idx}))
                      .filter((item) => item.opt.kind !== 'audio')
                      .map(({opt, idx}) => {
                        const active = idx === selectedIndex;
                        const optSize = formatBytes(opt.sizeBytes);
                        return (
                          <button
                            key={opt.url}
                            type="button"
                            onClick={() => {
                              setSelectedIndex(idx);
                              setCustomHeight(0);
                            }}
                            className={`w-full min-h-[48px] px-4 flex items-center justify-between gap-3 transition-colors cursor-pointer ${
                              active ? 'bg-[#F7F7F5]' : 'bg-white hover:bg-[#FAFAFA]'
                            }`}
                          >
                            <div className="text-left min-w-0">
                              <p className="text-[14px] font-medium text-[#111111] truncate">
                                {opt.label}
                              </p>
                              <p className="text-[12px] text-[#666662] tabular-nums">
                                {opt.format}
                                {optSize ? ` · ${optSize}` : ''}
                              </p>
                            </div>
                            <span
                              className={`w-5 h-5 rounded-full flex items-center justify-center shrink-0 ${
                                active
                                  ? 'bg-[#111111] text-white'
                                  : 'border border-[#CBCBC6] bg-white'
                              }`}
                            >
                              {active && <Check className="w-3 h-3 stroke-[2.5]" />}
                            </span>
                          </button>
                        );
                      })}
                  </div>
                )}

                <div>
                  <p className="text-[12px] font-medium text-[#666662] mb-2">Resolution</p>
                  <div className="grid grid-cols-3 gap-1.5">
                    {[
                      {label: 'Auto', height: 0},
                      {label: '2160p', height: 2160},
                      {label: '1440p', height: 1440},
                      {label: '1080p', height: 1080},
                      {label: '720p', height: 720},
                      {label: '480p', height: 480},
                    ].map((res) => {
                      const active = customHeight === res.height;
                      return (
                        <button
                          key={res.height}
                          type="button"
                          onClick={() => setCustomHeight(res.height)}
                          className={`min-h-[40px] px-2 rounded-xl text-[13px] font-medium transition-colors cursor-pointer tabular-nums ${
                            active
                              ? 'bg-[#111111] text-white'
                              : 'bg-[#F4F4F1] text-[#3A3A37] hover:bg-[#E9E9E4]'
                          }`}
                        >
                          {res.label}
                        </button>
                      );
                    })}
                  </div>
                </div>
              </div>
            ) : (
              <div className="mt-3 rounded-2xl border border-[#EFEFEB] divide-y divide-[#F3F3F0] overflow-hidden">
                {[
                  {id: 'mp3-320' as const, title: 'MP3 · 320 kbps', meta: 'High quality'},
                  {id: 'mp3-192' as const, title: 'MP3 · 192 kbps', meta: 'Balanced'},
                  {id: 'mp3-128' as const, title: 'MP3 · 128 kbps', meta: 'Smaller file'},
                  {id: 'm4a' as const, title: 'M4A · 192 kbps', meta: 'Original container'},
                ].map((item) => {
                  const active = audioPreset === item.id;
                  return (
                    <button
                      key={item.id}
                      type="button"
                      onClick={() => setAudioPreset(item.id)}
                      className={`w-full min-h-[50px] px-4 flex items-center justify-between gap-3 transition-colors cursor-pointer ${
                        active ? 'bg-[#F7F7F5]' : 'bg-white hover:bg-[#FAFAFA]'
                      }`}
                    >
                      <div className="text-left min-w-0">
                        <p className="text-[14px] font-medium text-[#111111] tabular-nums">
                          {item.title}
                        </p>
                        <p className="text-[12px] text-[#666662]">{item.meta}</p>
                      </div>
                      <span
                        className={`w-5 h-5 rounded-full flex items-center justify-center shrink-0 ${
                          active
                            ? 'bg-[#111111] text-white'
                            : 'border border-[#CBCBC6] bg-white'
                        }`}
                      >
                        {active && <Check className="w-3 h-3 stroke-[2.5]" />}
                      </span>
                    </button>
                  );
                })}
              </div>
            )}

            <button
              type="button"
              disabled={downloading}
              onClick={() => void handleSaveMedia()}
              className="mt-5 w-full min-h-[48px] px-5 rounded-xl bg-[#111111] text-white text-[15px] font-medium flex items-center justify-center gap-2 hover:bg-[#262626] disabled:opacity-60 disabled:cursor-not-allowed transition-colors cursor-pointer"
            >
              {downloading ? (
                <>
                  <Loader2 className="w-4 h-4 animate-spin" />
                  <span>Downloading...</span>
                </>
              ) : (
                <>
                  <ArrowDown className="w-4 h-4" />
                  <span>Save to phone</span>
                </>
              )}
            </button>
              </>
            ) : null}
          </section>
        </div>
      )}

      {/* Phone-Model Quiet Saved Sheet */}
      {showSavedSheet && (
        <div className="fixed inset-0 z-50 flex items-end sm:items-center justify-center p-0 sm:p-4">
          <div
            onClick={() => setShowSavedSheet(false)}
            className="absolute inset-0 bg-black/35"
          />
          <div
            role="dialog"
            aria-modal="true"
            className="relative w-full sm:max-w-[360px] bg-white rounded-t-[28px] sm:rounded-[24px] p-6 pb-[max(1.5rem,env(safe-area-inset-bottom))] border border-[#ECECE8]"
          >
            <div className="w-9 h-1 bg-[#DEDED9] rounded-full mx-auto mb-4 sm:hidden" />

            <div className="flex items-center gap-3.5">
              <div className="w-11 h-11 rounded-2xl bg-[#111111] text-white flex items-center justify-center shrink-0">
                <Check className="w-5 h-5 stroke-[2.5]" />
              </div>
              <div>
                <h2 className="text-[17px] font-semibold text-[#111111]">Saved to device</h2>
                <p className="text-[13px] text-[#666662]">Your file download has started silently.</p>
              </div>
            </div>

            <div className="mt-5 flex items-center gap-2.5">
              <button
                type="button"
                onClick={() => setShowSavedSheet(false)}
                className="flex-1 min-h-[44px] rounded-xl bg-[#F3F3F0] text-[14px] font-medium text-[#111111] hover:bg-[#E9E9E4] transition-colors cursor-pointer"
              >
                Done
              </button>
              {canShareToGallery && (
                <button
                  type="button"
                  onClick={() => void handleShareToGallery()}
                  className="flex-1 min-h-[44px] rounded-xl bg-[#111111] text-white text-[14px] font-medium hover:bg-[#262626] transition-colors cursor-pointer"
                >
                  Save to Gallery
                </button>
              )}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
