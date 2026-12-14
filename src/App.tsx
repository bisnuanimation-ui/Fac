import {useEffect, useRef, useState, type FormEvent} from 'react';
import {AnimatePresence, motion} from 'motion/react';
import {
  ArrowDown,
  Bell,
  Check,
  ClipboardPaste,
  Film,
  FolderDown,
  Link2,
  Loader2,
  Music,
  X,
} from 'lucide-react';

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

const PERMISSIONS_STORAGE_KEY = 'linkdrop_permissions_v1';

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

async function sendDownloadNotification(title: string) {
  try {
    if (typeof Notification === 'undefined' || Notification.permission !== 'granted') return;
    if ('serviceWorker' in navigator) {
      const reg = await navigator.serviceWorker.ready;
      await reg.showNotification('ডাউনলোড সম্পন্ন', {
        body: title || 'ভিডিওটি আপনার ডিভাইসে সেভ হয়েছে।',
        icon: '/icon.svg',
        badge: '/icon.svg',
      });
    } else {
      new Notification('ডাউনলোড সম্পন্ন', {
        body: title || 'ভিডিওটি আপনার ডিভাইসে সেভ হয়েছে।',
        icon: '/icon.svg',
      });
    }
  } catch {
    // Ignore notification errors on restricted environments
  }
}

export default function App() {
  const inputRef = useRef<HTMLInputElement>(null);
  const [url, setUrl] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<ProcessResult | null>(null);
  const [selectedIndex, setSelectedIndex] = useState(0);
  const [downloadMode, setDownloadMode] = useState<'video' | 'audio'>('video');
  const [customHeight, setCustomHeight] = useState<number>(0); // 0 = original
  const [audioPreset, setAudioPreset] = useState<'mp3-320' | 'mp3-192' | 'mp3-128' | 'm4a'>('mp3-192');
  const [thumbFailed, setThumbFailed] = useState(false);
  const [downloading, setDownloading] = useState(false);
  const [savedVideoFile, setSavedVideoFile] = useState<File | null>(null);
  const [showStartedModal, setShowStartedModal] = useState(false);

  // First-launch permission sheet
  const [showPermissions, setShowPermissions] = useState(false);
  const [requestingPermissions, setRequestingPermissions] = useState(false);

  const selectedOption = result?.options[selectedIndex] ?? null;

  async function processLink(targetUrl: string) {
    const cleaned = cleanUrlInput(targetUrl);
    if (!cleaned) {
      setError('প্রথমে একটি ভিডিও লিংক পেস্ট করুন।');
      inputRef.current?.focus();
      return;
    }

    setLoading(true);
    setError(null);
    setResult(null);
    setSelectedIndex(0);
    setDownloadMode('video');
    setCustomHeight(0);
    setThumbFailed(false);
    setSavedVideoFile(null);
    setShowStartedModal(false);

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
        setError(
          payload && 'error' in payload && payload.error
            ? payload.error
            : 'এই লিংকটি থেকে ভিডিও পাওয়া যায়নি।',
        );
        return;
      }

      setResult(payload);
    } catch {
      setError('সংযোগে সমস্যা হয়েছে। আবার চেষ্টা করুন।');
    } finally {
      setLoading(false);
    }
  }

  // Handle first-launch permissions & incoming Android Share Target links
  useEffect(() => {
    const params = new URLSearchParams(window.location.search);
    const sharedRaw = params.get('url') || params.get('text') || '';
    const sharedUrl = sharedRaw ? cleanUrlInput(sharedRaw) : '';

    if (sharedUrl && /^https?:\/\//i.test(sharedUrl)) {
      setUrl(sharedUrl);
      window.history.replaceState({}, '', '/');
      void processLink(sharedUrl);
      return;
    }

    try {
      const done = window.localStorage.getItem(PERMISSIONS_STORAGE_KEY);
      if (!done) {
        setShowPermissions(true);
      }
    } catch {
      // Ignore storage access errors
    }
  }, []);

  async function handleGrantPermissions() {
    setRequestingPermissions(true);
    try {
      // 1. Storage persistence permission
      if (navigator.storage && typeof navigator.storage.persist === 'function') {
        await navigator.storage.persist().catch(() => false);
      }
      // 2. Notification permission
      if (typeof Notification !== 'undefined' && Notification.permission === 'default') {
        await Notification.requestPermission().catch(() => 'default');
      }
      // 3. Probe clipboard permission smoothly if supported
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
      window.setTimeout(() => inputRef.current?.focus(), 150);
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
        setShowStartedModal(false);
        inputRef.current?.focus();
      } else {
        inputRef.current?.focus();
      }
    } catch {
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
    setShowStartedModal(false);
    inputRef.current?.focus();
  }

  async function handleSaveVideo() {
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
          ? 'এই লিংকটি থেকে অডিও ফাইল ডাউনলোড করা যায়নি।'
          : 'এই লিংকটি থেকে আসল ভিডিও ফাইল ডাউনলোড করা যায়নি।';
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
        setError('সঠিক মিডিয়া ফাইল পাওয়া যায়নি। অন্য লিংক দিয়ে চেষ্টা করুন।');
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
          .slice(0, 60) || `video_${Date.now()}`;
      const filename = `${safeBase}.${ext}`;
      const videoFile = new File([blob], filename, {type: contentType});

      setSavedVideoFile(videoFile);

      // Save real video file with video/* MIME type so mobile Gallery indexes it
      const objectUrl = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = objectUrl;
      link.download = filename;
      document.body.appendChild(link);
      link.click();
      link.remove();
      window.setTimeout(() => URL.revokeObjectURL(objectUrl), 15_000);

      void sendDownloadNotification(result.title);

      // Close format sheet and show confirmation modal
      setResult(null);
      setShowStartedModal(true);
    } catch {
      setResult(null);
      setError('ডাউনলোডের সময় সমস্যা হয়েছে। আবার চেষ্টা করুন।');
    } finally {
      setDownloading(false);
    }
  }

  async function handleViewOrShareGallery() {
    if (savedVideoFile && navigator.canShare && navigator.canShare({files: [savedVideoFile]})) {
      try {
        await navigator.share({
          files: [savedVideoFile],
          title: 'ভিডিও',
        });
      } catch {
        // User dismissed share sheet
      }
    }
    setShowStartedModal(false);
  }

  const canShareToGallery =
    savedVideoFile !== null &&
    typeof navigator !== 'undefined' &&
    typeof navigator.canShare === 'function' &&
    navigator.canShare({files: [savedVideoFile]});

  return (
    <main className="min-h-[100dvh] w-full flex flex-col items-center justify-center px-5 py-12 bg-[#FAFAFA] text-[#111111]">
      <div className="w-full max-w-[560px] flex flex-col items-center">
        <motion.h1
          initial={{opacity: 0, y: 8}}
          animate={{opacity: 1, y: 0}}
          transition={{duration: 0.35, ease: [0.16, 1, 0.3, 1]}}
          className="text-[28px] sm:text-[34px] font-semibold tracking-[-0.02em] text-[#111111] mb-7 text-center text-balance"
        >
          ভিডিও ডাউনলোডার
        </motion.h1>

        <motion.form
          onSubmit={handleSubmit}
          initial={{opacity: 0, y: 12}}
          animate={{opacity: 1, y: 0}}
          transition={{duration: 0.4, delay: 0.05, ease: [0.16, 1, 0.3, 1]}}
          className="w-full"
          noValidate
        >
          <div className="w-full bg-white rounded-2xl border border-[#E6E6E3] shadow-[0_1px_2px_rgba(0,0,0,0.03),0_12px_32px_rgba(0,0,0,0.04)] p-2 flex flex-col sm:flex-row items-stretch sm:items-center gap-2 focus-within:border-[#111111] focus-within:ring-4 focus-within:ring-[#111111]/[0.04] transition-all duration-200">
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
                placeholder="এখানে ভিডিও লিংক পেস্ট করুন"
                aria-label="ভিডিও লিংক"
                className="w-full min-w-0 min-h-[46px] bg-transparent text-[15px] sm:text-[16px] text-[#111111] placeholder:text-[#8E8E8A] focus:outline-none"
              />

              {url ? (
                <button
                  type="button"
                  onClick={handleClear}
                  aria-label="মুছে ফেলুন"
                  className="min-h-[44px] min-w-[44px] flex items-center justify-center rounded-xl text-[#6E6E6A] hover:text-[#111111] hover:bg-[#F3F3F1] transition-colors shrink-0 cursor-pointer"
                >
                  <X className="w-4 h-4" />
                </button>
              ) : (
                <button
                  type="button"
                  onClick={() => void handlePaste()}
                  className="min-h-[44px] px-3 flex items-center gap-1.5 rounded-xl text-[14px] font-medium text-[#4A4A47] hover:text-[#111111] hover:bg-[#F3F3F1] transition-colors shrink-0 whitespace-nowrap cursor-pointer"
                >
                  <ClipboardPaste className="w-4 h-4" />
                  <span>পেস্ট</span>
                </button>
              )}
            </div>

            <button
              type="submit"
              disabled={loading}
              className="min-h-[48px] px-6 rounded-xl bg-[#111111] text-white text-[15px] font-medium flex items-center justify-center gap-2 hover:bg-[#262626] active:scale-[0.98] disabled:opacity-60 disabled:cursor-not-allowed transition-all duration-150 shrink-0 whitespace-nowrap cursor-pointer"
            >
              {loading ? (
                <>
                  <Loader2 className="w-4 h-4 animate-spin" />
                  <span>প্রসেস হচ্ছে...</span>
                </>
              ) : (
                <>
                  <ArrowDown className="w-4 h-4" />
                  <span>ডাউনলোড</span>
                </>
              )}
            </button>
          </div>
        </motion.form>

        <AnimatePresence>
          {error && (
            <motion.p
              key="error"
              initial={{opacity: 0, y: 6}}
              animate={{opacity: 1, y: 0}}
              exit={{opacity: 0, y: -4}}
              transition={{duration: 0.2, ease: [0.16, 1, 0.3, 1]}}
              role="alert"
              className="mt-4 text-[14px] text-[#B42318] text-center px-2"
            >
              {error}
            </motion.p>
          )}
        </AnimatePresence>
      </div>

      {/* First-Launch Permission Setup Sheet */}
      <AnimatePresence>
        {showPermissions && (
          <div className="fixed inset-0 z-50 flex items-end sm:items-center justify-center p-0 sm:p-4">
            <motion.div
              initial={{opacity: 0}}
              animate={{opacity: 1}}
              exit={{opacity: 0}}
              transition={{duration: 0.2}}
              onClick={handleSkipPermissions}
              className="absolute inset-0 bg-black/40 backdrop-blur-[2px]"
            />
            <motion.div
              initial={{opacity: 0, y: 32}}
              animate={{opacity: 1, y: 0}}
              exit={{opacity: 0, y: 24}}
              transition={{duration: 0.26, ease: [0.16, 1, 0.3, 1]}}
              role="dialog"
              aria-modal="true"
              aria-labelledby="perm-title"
              className="relative w-full sm:max-w-[420px] bg-white rounded-t-3xl sm:rounded-3xl p-6 pb-[max(1.5rem,env(safe-area-inset-bottom))] shadow-[0_24px_64px_rgba(0,0,0,0.18)]"
            >
              <div className="w-10 h-1 bg-[#E4E4E0] rounded-full mx-auto mb-5 sm:hidden" />

              <h2 id="perm-title" className="text-[20px] font-semibold text-[#111111]">
                শুরু করার অনুমতি দিন
              </h2>
              <p className="mt-1.5 text-[14px] text-[#6E6E6A]">
                দ্রুত ও নির্ভুলভাবে ভিডিও ডাউনলোড ও সেভ করার জন্য নিচের অনুমতিগুলো চালু করুন।
              </p>

              <div className="mt-5 divide-y divide-[#F0F0EC]">
                <div className="py-3 flex items-start gap-3.5">
                  <div className="w-10 h-10 rounded-xl bg-[#F4F4F1] flex items-center justify-center shrink-0 text-[#111111]">
                    <FolderDown className="w-5 h-5" />
                  </div>
                  <div>
                    <p className="text-[15px] font-medium text-[#111111]">ফাইল ও স্টোরেজ</p>
                    <p className="text-[13px] text-[#6E6E6A]">ভিডিও ফাইল নিরাপদে ডিভাইসে সংরক্ষণ করতে।</p>
                  </div>
                </div>

                <div className="py-3 flex items-start gap-3.5">
                  <div className="w-10 h-10 rounded-xl bg-[#F4F4F1] flex items-center justify-center shrink-0 text-[#111111]">
                    <Bell className="w-5 h-5" />
                  </div>
                  <div>
                    <p className="text-[15px] font-medium text-[#111111]">নোটিফিকেশন</p>
                    <p className="text-[13px] text-[#6E6E6A]">ডাউনলোড শেষ হলে সাথে সাথে জানাতে।</p>
                  </div>
                </div>

                <div className="py-3 flex items-start gap-3.5">
                  <div className="w-10 h-10 rounded-xl bg-[#F4F4F1] flex items-center justify-center shrink-0 text-[#111111]">
                    <Link2 className="w-5 h-5" />
                  </div>
                  <div>
                    <p className="text-[15px] font-medium text-[#111111]">লিংক ও শেয়ার</p>
                    <p className="text-[13px] text-[#6E6E6A]">অন্য অ্যাপ থেকে শেয়ার করা লিংক সরাসরি নিতে।</p>
                  </div>
                </div>
              </div>

              <div className="mt-6 flex items-center gap-2.5">
                <button
                  type="button"
                  onClick={handleSkipPermissions}
                  className="min-h-[48px] px-4 rounded-xl text-[14px] font-medium text-[#5C5C58] hover:text-[#111111] hover:bg-[#F3F3F1] transition-colors cursor-pointer whitespace-nowrap"
                >
                  এখন না
                </button>
                <button
                  type="button"
                  disabled={requestingPermissions}
                  onClick={() => void handleGrantPermissions()}
                  className="flex-1 min-h-[48px] px-5 rounded-xl bg-[#111111] text-white text-[15px] font-medium flex items-center justify-center gap-2 hover:bg-[#262626] active:scale-[0.98] disabled:opacity-60 transition-all cursor-pointer whitespace-nowrap"
                >
                  {requestingPermissions ? (
                    <Loader2 className="w-4 h-4 animate-spin" />
                  ) : (
                    <span>অনুমতি দিন</span>
                  )}
                </button>
              </div>
            </motion.div>
          </div>
        )}
      </AnimatePresence>

      {/* Bottom Sheet Format Picker (like the mobile Share Sheet download flow) */}
      <AnimatePresence>
        {result && selectedOption && (
          <div className="fixed inset-0 z-50 flex items-end sm:items-center justify-center p-0 sm:p-4">
            <motion.div
              initial={{opacity: 0}}
              animate={{opacity: 1}}
              exit={{opacity: 0}}
              transition={{duration: 0.2}}
              onClick={() => {
                if (!downloading) setResult(null);
              }}
              className="absolute inset-0 bg-black/45 backdrop-blur-[2px]"
            />
            <motion.section
              initial={{opacity: 0, y: 40}}
              animate={{opacity: 1, y: 0}}
              exit={{opacity: 0, y: 32}}
              transition={{duration: 0.26, ease: [0.16, 1, 0.3, 1]}}
              role="dialog"
              aria-modal="true"
              aria-label="ডাউনলোড ফরম্যাট নির্বাচন করুন"
              className="relative w-full sm:max-w-[440px] bg-white rounded-t-3xl sm:rounded-3xl p-5 sm:p-6 pb-[max(1.5rem,env(safe-area-inset-bottom))] shadow-[0_24px_64px_rgba(0,0,0,0.2)]"
            >
              <div className="w-10 h-1 bg-[#E4E4E0] rounded-full mx-auto mb-4 sm:hidden" />

              <div className="flex items-center justify-between mb-4">
                <h2 className="text-[18px] font-semibold text-[#111111]">ডাউনলোড</h2>
                <button
                  type="button"
                  disabled={downloading}
                  onClick={() => setResult(null)}
                  aria-label="বন্ধ করুন"
                  className="min-h-[40px] min-w-[40px] flex items-center justify-center rounded-xl text-[#6E6E6A] hover:text-[#111111] hover:bg-[#F3F3F1] transition-colors cursor-pointer"
                >
                  <X className="w-5 h-5" />
                </button>
              </div>

              <div className="flex items-center gap-3.5 pb-4 border-b border-[#F0F0EC]">
                <div className="w-20 h-14 rounded-xl bg-[#F2F2EF] overflow-hidden shrink-0 flex items-center justify-center">
                  {result.thumbnail && !thumbFailed ? (
                    <img
                      src={result.thumbnail}
                      alt={result.title}
                      referrerPolicy="no-referrer"
                      onError={() => setThumbFailed(true)}
                      className="w-full h-full object-cover"
                    />
                  ) : (
                    <Film className="w-5 h-5 text-[#8E8E8A]" />
                  )}
                </div>
                <div className="min-w-0 flex-1">
                  <p className="text-[15px] font-medium text-[#111111] leading-snug line-clamp-2 break-words">
                    {result.title}
                  </p>
                  <p className="mt-1 text-[12px] text-[#6E6E6A] truncate">{result.sourceHost}</p>
                </div>
              </div>

              {/* Mode selector: Video vs Audio */}
              <div className="mt-4 grid grid-cols-2 gap-1 p-1 bg-[#F4F4F1] rounded-xl">
                <button
                  type="button"
                  onClick={() => setDownloadMode('video')}
                  className={`min-h-[42px] rounded-lg text-[14px] font-medium flex items-center justify-center gap-1.5 transition-all cursor-pointer ${
                    downloadMode === 'video'
                      ? 'bg-white text-[#111111] shadow-[0_1px_2px_rgba(0,0,0,0.06)]'
                      : 'text-[#5C5C58] hover:text-[#111111]'
                  }`}
                >
                  <Film className="w-4 h-4" />
                  <span>ভিডিও (MP4)</span>
                </button>
                <button
                  type="button"
                  onClick={() => setDownloadMode('audio')}
                  className={`min-h-[42px] rounded-lg text-[14px] font-medium flex items-center justify-center gap-1.5 transition-all cursor-pointer ${
                    downloadMode === 'audio'
                      ? 'bg-white text-[#111111] shadow-[0_1px_2px_rgba(0,0,0,0.06)]'
                      : 'text-[#5C5C58] hover:text-[#111111]'
                  }`}
                >
                  <Music className="w-4 h-4" />
                  <span>অডিও (MP3/M4A)</span>
                </button>
              </div>

              {downloadMode === 'video' ? (
                <div className="mt-3 max-h-[44vh] overflow-y-auto pr-0.5 flex flex-col gap-3">
                  {result.options.filter((o) => o.kind !== 'audio').length > 1 && (
                    <div className="flex flex-col gap-1">
                      <p className="px-3.5 text-[12px] font-medium text-[#6E6E6A]">সোর্স কোয়ালিটি</p>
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
                              className={`w-full min-h-[50px] px-3.5 rounded-xl flex items-center justify-between gap-3 transition-colors cursor-pointer ${
                                active ? 'bg-[#F4F4F1]' : 'hover:bg-[#F8F8F6]'
                              }`}
                            >
                              <div className="text-left min-w-0">
                                <p className="text-[14px] font-medium text-[#111111] truncate">
                                  {opt.label}
                                </p>
                                <p className="text-[12px] text-[#6E6E6A] tabular-nums">
                                  {opt.format}
                                  {optSize ? ` · ${optSize}` : ''}
                                </p>
                              </div>
                              <span
                                className={`w-5 h-5 rounded-full flex items-center justify-center shrink-0 transition-colors ${
                                  active
                                    ? 'bg-[#111111] text-white'
                                    : 'border border-[#C9C9C4] bg-white'
                                }`}
                              >
                                {active && <Check className="w-3.5 h-3.5 stroke-[2.5]" />}
                              </span>
                            </button>
                          );
                        })}
                    </div>
                  )}

                  <div className="flex flex-col gap-1.5">
                    <p className="px-3.5 text-[12px] font-medium text-[#6E6E6A]">রেজুলেশন কাস্টমাইজ করুন</p>
                    <div className="grid grid-cols-3 gap-1.5 px-1">
                      {[
                        {label: 'মূল (Auto)', height: 0},
                        {label: '4K · 2160p', height: 2160},
                        {label: '2K · 1440p', height: 1440},
                        {label: '1080p HD', height: 1080},
                        {label: '720p HD', height: 720},
                        {label: '480p SD', height: 480},
                      ].map((res) => {
                        const active = customHeight === res.height;
                        return (
                          <button
                            key={res.height}
                            type="button"
                            onClick={() => setCustomHeight(res.height)}
                            className={`min-h-[42px] px-2 rounded-xl text-[12px] font-medium transition-all cursor-pointer whitespace-nowrap tabular-nums ${
                              active
                                ? 'bg-[#111111] text-white'
                                : 'bg-[#F4F4F1] text-[#3A3A37] hover:bg-[#EAEAE5]'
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
                <div className="mt-3 flex flex-col gap-1">
                  <p className="px-3.5 text-[12px] font-medium text-[#6E6E6A] mb-0.5">
                    অডিও কোয়ালিটি বেছে নিন
                  </p>
                  {[
                    {id: 'mp3-320' as const, title: 'MP3 High Quality', meta: '320 kbps · সেরা সাউন্ড'},
                    {id: 'mp3-192' as const, title: 'MP3 Standard', meta: '192 kbps · ব্যালান্সড'},
                    {id: 'mp3-128' as const, title: 'MP3 Fast', meta: '128 kbps · কম সাইজ'},
                    {id: 'm4a' as const, title: 'M4A Original', meta: '192 kbps · ক্লিয়ার অডিও'},
                  ].map((item) => {
                    const active = audioPreset === item.id;
                    return (
                      <button
                        key={item.id}
                        type="button"
                        onClick={() => setAudioPreset(item.id)}
                        className={`w-full min-h-[52px] px-3.5 rounded-xl flex items-center justify-between gap-3 transition-colors cursor-pointer ${
                          active ? 'bg-[#F4F4F1]' : 'hover:bg-[#F8F8F6]'
                        }`}
                      >
                        <div className="flex items-center gap-3 min-w-0">
                          <Music className="w-5 h-5 text-[#4A4A47] shrink-0" />
                          <div className="text-left min-w-0">
                            <p className="text-[15px] font-medium text-[#111111] truncate">
                              {item.title}
                            </p>
                            <p className="text-[12px] text-[#6E6E6A] tabular-nums">{item.meta}</p>
                          </div>
                        </div>
                        <span
                          className={`w-5 h-5 rounded-full flex items-center justify-center shrink-0 transition-colors ${
                            active
                              ? 'bg-[#111111] text-white'
                              : 'border border-[#C9C9C4] bg-white'
                          }`}
                        >
                          {active && <Check className="w-3.5 h-3.5 stroke-[2.5]" />}
                        </span>
                      </button>
                    );
                  })}
                </div>
              )}

              <button
                type="button"
                disabled={downloading}
                onClick={() => void handleSaveVideo()}
                className="mt-5 w-full min-h-[50px] px-5 rounded-xl bg-[#111111] text-white text-[15px] font-medium flex items-center justify-center gap-2 hover:bg-[#262626] active:scale-[0.98] disabled:opacity-60 disabled:cursor-not-allowed transition-all duration-150 cursor-pointer whitespace-nowrap"
              >
                {downloading ? (
                  <>
                    <Loader2 className="w-4 h-4 animate-spin" />
                    <span>ডাউনলোড হচ্ছে...</span>
                  </>
                ) : (
                  <>
                    <ArrowDown className="w-4 h-4" />
                    <span>ডাউনলোড</span>
                  </>
                )}
              </button>
            </motion.section>
          </div>
        )}
      </AnimatePresence>

      {/* Download Started Confirmation Modal */}
      <AnimatePresence>
        {showStartedModal && (
          <div className="fixed inset-0 z-50 flex items-center justify-center p-5">
            <motion.div
              initial={{opacity: 0}}
              animate={{opacity: 1}}
              exit={{opacity: 0}}
              transition={{duration: 0.2}}
              onClick={() => setShowStartedModal(false)}
              className="absolute inset-0 bg-black/45 backdrop-blur-[2px]"
            />
            <motion.div
              initial={{opacity: 0, scale: 0.94, y: 8}}
              animate={{opacity: 1, scale: 1, y: 0}}
              exit={{opacity: 0, scale: 0.96, y: 4}}
              transition={{duration: 0.22, ease: [0.16, 1, 0.3, 1]}}
              role="dialog"
              aria-modal="true"
              className="relative w-full max-w-[340px] bg-white rounded-3xl p-6 text-center shadow-[0_24px_64px_rgba(0,0,0,0.22)]"
            >
              <div className="w-14 h-14 rounded-2xl bg-[#111111] text-white flex items-center justify-center mx-auto mb-4">
                <Check className="w-7 h-7 stroke-[2.5]" />
              </div>

              <h2 className="text-[19px] font-semibold text-[#111111]">ডাউনলোড শুরু হয়েছে!</h2>
              <p className="mt-1 text-[13px] text-[#6E6E6A]">
                ভিডিওটি আপনার ডিভাইসে সংরক্ষণ করা হয়েছে।
              </p>

              <div className="mt-5 flex items-center gap-2.5">
                <button
                  type="button"
                  onClick={() => setShowStartedModal(false)}
                  className="flex-1 min-h-[46px] rounded-xl bg-[#F3F3F1] text-[14px] font-medium text-[#111111] hover:bg-[#E8E8E4] transition-colors cursor-pointer whitespace-nowrap"
                >
                  এখন না
                </button>
                <button
                  type="button"
                  onClick={() => void handleViewOrShareGallery()}
                  className="flex-1 min-h-[46px] rounded-xl bg-[#111111] text-white text-[14px] font-medium hover:bg-[#262626] transition-colors cursor-pointer whitespace-nowrap"
                >
                  {canShareToGallery ? 'গ্যালারিতে সেভ' : 'ঠিক আছে'}
                </button>
              </div>
            </motion.div>
          </div>
        )}
      </AnimatePresence>
    </main>
  );
}
