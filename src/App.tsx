import {useCallback, useEffect, useMemo, useRef, useState, type ChangeEvent, type FormEvent, type PointerEvent as ReactPointerEvent} from 'react';
import {
  ArrowDown,
  ArrowDownUp,
  ArrowLeft,
  ArrowLeftRight,
  Bell,
  Check,
  CheckSquare,
  ChevronDown,
  ChevronRight,
  Clipboard,
  Cloud,
  CloudOff,
  Disc3,
  Download,
  Eraser,
  Eye,
  EyeOff,
  Film,
  FolderOpen,
  HardDrive,
  Headphones,
  Heart,
  History,
  Image as ImageIcon,
  Info,
  Link2,
  ListVideo,
  Loader2,
  Lock,
  LogOut,
  Maximize2,
  Minimize2,
  Moon,
  MoreVertical,
  Music,
  Palette,
  Pause,
  Phone,
  PictureInPicture2,
  Play,
  Plus,
  Ratio,
  RefreshCw,
  Repeat,
  RotateCcw,
  Scissors,
  Settings,
  Share2,
  Shield,
  Shuffle,
  SkipBack,
  SkipForward,
  Sliders,
  Square,
  Subtitles,
  Sun,
  Timer,
  Trash2,
  Unlock,
  Upload,
  User,
  Volume2,
  VolumeX,
  X,
} from 'lucide-react';
import type {User as FirebaseUser} from 'firebase/auth';
import {ALL_COUNTRIES, type CountryDialOption} from './countries';
import {
  ADMIN_EMAIL,
  ADMIN_SECRET_PIN,
  deleteAdminPhoneSignup,
  fetchAdminPhoneSignups,
  getLocalSignupCache,
  isAdminPhoneNumber,
  signInAdminWithGoogle,
  signOutAdmin,
  submitPhoneSignup,
  subscribeToAuth,
  type PhoneSignupRecord,
} from './firebase';
import {DEFAULT_REMOTE_SETTINGS, fetchAppRemoteSettings, type AppRemoteSettings} from './remoteConfig';
import {deleteVaultItem, listVaultItems, saveVaultItem, type VaultItemRecord} from './vaultStorage';

interface LocalMediaItem {
  id: string;
  title: string;
  artistOrMeta: string;
  file: File;
  objectUrl: string;
  thumbnailUrl: string | null;
  durationSec: number;
  width: number;
  height: number;
  sizeBytes: number;
  isAudioOnly: boolean;
  folderName: string;
}

interface SubtitleCue {
  start: number;
  end: number;
  text: string;
}

interface AppThemeConfig {
  id: string;
  name: string;
  bg: string;
  surface: string;
  surfaceAlt: string;
  border: string;
  text: string;
  muted: string;
  accent: string;
  accentText: string;
  isLight?: boolean;
}

type LoopMode = 'once' | 'repeat1' | 'loopAll' | 'shuffle';

const APP_THEMES: AppThemeConfig[] = [
  {
    id: 'playit-dark',
    name: 'PLAYit Dark',
    bg: '#0D0D0F',
    surface: '#16171A',
    surfaceAlt: '#1E2025',
    border: '#26282E',
    text: '#FFFFFF',
    muted: '#9BA0A8',
    accent: '#00D65B',
    accentText: '#071B0E',
  },
  {
    id: 'amoled-emerald',
    name: 'AMOLED Emerald',
    bg: '#000000',
    surface: '#111214',
    surfaceAlt: '#1A1C20',
    border: '#23262C',
    text: '#FFFFFF',
    muted: '#8E939D',
    accent: '#10B981',
    accentText: '#041C13',
  },
  {
    id: 'midnight-blue',
    name: 'Midnight Blue',
    bg: '#0B1120',
    surface: '#121B2E',
    surfaceAlt: '#19243D',
    border: '#253352',
    text: '#F8FAFC',
    muted: '#94A3B8',
    accent: '#3B82F6',
    accentText: '#FFFFFF',
  },
  {
    id: 'royal-crimson',
    name: 'Royal Crimson',
    bg: '#110B0E',
    surface: '#1B1217',
    surfaceAlt: '#261920',
    border: '#38242E',
    text: '#FFF5F7',
    muted: '#B49AA6',
    accent: '#F43F5E',
    accentText: '#FFFFFF',
  },
  {
    id: 'classic-light',
    name: 'Classic Light',
    bg: '#F7F7F5',
    surface: '#FFFFFF',
    surfaceAlt: '#F0F0EC',
    border: '#E4E4DF',
    text: '#111111',
    muted: '#666662',
    accent: '#111111',
    accentText: '#FFFFFF',
    isLight: true,
  },
];

const APP_LOGO_SRC = '/app-logo.jpg';
const SIGNED_PHONE_KEY = 'local_downloader_signed_phone_v1';
const PERMISSIONS_DONE_KEY = 'local_downloader_permissions_v1';
const THEME_STORAGE_KEY = 'local_downloader_theme_v1';
const CUSTOM_THEME_PHOTO_KEY = 'local_downloader_custom_theme_photo_v1';
const VAULT_PIN_KEY = 'local_downloader_vault_pin_v1';
const CLOUD_BACKUP_DECISION_KEY = 'local_downloader_cloud_backup_v1';
const RECENT_IDS_KEY = 'local_downloader_recent_ids_v1';
const FAVORITES_KEY = 'local_downloader_favorites_v1';
const RESUME_POS_KEY = 'local_downloader_resume_v1';
const UNITY_DOWNLOAD_COUNT_KEY = 'local_downloader_unity_download_count_v1';
const UNITY_GAME_ID = '800541854';
const UNITY_TEST_MODE = true;
const UNITY_PRE_AD_SECONDS = 3;
const SPEED_OPTIONS = [0.5, 0.75, 1.0, 1.25, 1.5, 2.0];
const EQ_PRESETS = ['Normal', 'Bass Boost', 'Pop', 'Rock', 'Vocal'] as const;

function formatDuration(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds <= 0) return '00:00';
  const total = Math.floor(seconds);
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  if (h > 0) {
    return `${h}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
  }
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

function formatBytes(bytes: number): string {
  if (!bytes || !Number.isFinite(bytes) || bytes <= 0) return '0 KB';
  const mb = bytes / (1024 * 1024);
  if (mb >= 1024) return `${(mb / 1024).toFixed(2)} GB`;
  if (mb >= 1) return `${mb.toFixed(2)} MB`;
  return `${(bytes / 1024).toFixed(1)} KB`;
}

function parseTimestampSec(raw: string): number {
  const clean = raw.trim().replace(',', '.');
  const parts = clean.split(':').map(Number);
  if (parts.some((n) => !Number.isFinite(n))) return 0;
  if (parts.length === 3) return parts[0] * 3600 + parts[1] * 60 + parts[2];
  if (parts.length === 2) return parts[0] * 60 + parts[1];
  return 0;
}

function parseSubtitles(text: string): SubtitleCue[] {
  const blocks = text.replace(/\r/g, '').split(/\n{2,}/);
  const cues: SubtitleCue[] = [];
  for (const block of blocks) {
    const lines = block
      .split('\n')
      .map((l) => l.trim())
      .filter(Boolean);
    const arrowIdx = lines.findIndex((l) => l.includes('-->'));
    if (arrowIdx === -1) continue;
    const [rawStart, rawEnd] = lines[arrowIdx].split('-->').map((s) => s.trim().split(' ')[0]);
    const cueText = lines
      .slice(arrowIdx + 1)
      .join('\n')
      .replace(/<[^>]+>/g, '');
    if (!cueText) continue;
    cues.push({
      start: parseTimestampSec(rawStart),
      end: parseTimestampSec(rawEnd),
      text: cueText,
    });
  }
  return cues;
}

function encodeWavFromAudioBuffer(buffer: AudioBuffer): Blob {
  const numChannels = Math.min(buffer.numberOfChannels, 2);
  const sampleRate = buffer.sampleRate;
  const length = buffer.length;
  const bytesPerSample = 2;
  const dataSize = length * numChannels * bytesPerSample;
  const arrayBuffer = new ArrayBuffer(44 + dataSize);
  const view = new DataView(arrayBuffer);

  const writeStr = (offset: number, str: string) => {
    for (let i = 0; i < str.length; i++) {
      view.setUint8(offset + i, str.charCodeAt(i));
    }
  };

  writeStr(0, 'RIFF');
  view.setUint32(4, 36 + dataSize, true);
  writeStr(8, 'WAVE');
  writeStr(12, 'fmt ');
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, numChannels, true);
  view.setUint32(24, sampleRate, true);
  view.setUint32(28, sampleRate * numChannels * bytesPerSample, true);
  view.setUint16(32, numChannels * bytesPerSample, true);
  view.setUint16(34, 16, true);
  writeStr(36, 'data');
  view.setUint32(40, dataSize, true);

  const channels: Float32Array[] = [];
  for (let c = 0; c < numChannels; c++) {
    channels.push(buffer.getChannelData(c));
  }

  let offset = 44;
  for (let i = 0; i < length; i++) {
    for (let c = 0; c < numChannels; c++) {
      const sample = Math.max(-1, Math.min(1, channels[c][i] || 0));
      view.setInt16(offset, sample < 0 ? sample * 0x8000 : sample * 0x7fff, true);
      offset += 2;
    }
  }

  return new Blob([arrayBuffer], {type: 'audio/wav'});
}

function readVideoMetaAndThumb(
  objectUrl: string,
  isAudioOnly: boolean,
): Promise<{durationSec: number; width: number; height: number; thumbnailUrl: string | null}> {
  return new Promise((resolve) => {
    if (isAudioOnly) {
      const el = document.createElement('audio');
      el.preload = 'metadata';
      const timer = window.setTimeout(() => resolve({durationSec: 0, width: 0, height: 0, thumbnailUrl: null}), 2500);
      el.onloadedmetadata = () => {
        window.clearTimeout(timer);
        resolve({
          durationSec: Number.isFinite(el.duration) ? el.duration : 0,
          width: 0,
          height: 0,
          thumbnailUrl: null,
        });
      };
      el.onerror = () => {
        window.clearTimeout(timer);
        resolve({durationSec: 0, width: 0, height: 0, thumbnailUrl: null});
      };
      el.src = objectUrl;
      return;
    }

    const vid = document.createElement('video');
    vid.preload = 'metadata';
    vid.muted = true;
    vid.playsInline = true;
    let settled = false;
    const finish = (durationSec: number, width: number, height: number, thumbnailUrl: string | null) => {
      if (settled) return;
      settled = true;
      vid.removeAttribute('src');
      vid.load();
      resolve({durationSec, width, height, thumbnailUrl});
    };
    const timer = window.setTimeout(() => finish(0, 0, 0, null), 3500);

    vid.onloadeddata = () => {
      const dur = Number.isFinite(vid.duration) ? vid.duration : 0;
      const seekTarget = dur > 1 ? Math.min(1, dur * 0.25) : 0;
      try {
        vid.currentTime = seekTarget;
      } catch {
        finish(dur, vid.videoWidth || 0, vid.videoHeight || 0, null);
      }
    };

    vid.onseeked = () => {
      window.clearTimeout(timer);
      try {
        const w = vid.videoWidth || 320;
        const h = vid.videoHeight || 180;
        const canvas = document.createElement('canvas');
        canvas.width = 240;
        canvas.height = Math.max(120, Math.round((240 * h) / Math.max(w, 1)));
        const ctx = canvas.getContext('2d');
        if (ctx) {
          ctx.drawImage(vid, 0, 0, canvas.width, canvas.height);
          finish(
            Number.isFinite(vid.duration) ? vid.duration : 0,
            w,
            h,
            canvas.toDataURL('image/jpeg', 0.7),
          );
          return;
        }
      } catch {
        // Ignore capture failure
      }
      finish(Number.isFinite(vid.duration) ? vid.duration : 0, vid.videoWidth || 0, vid.videoHeight || 0, null);
    };

    vid.onerror = () => {
      window.clearTimeout(timer);
      finish(0, 0, 0, null);
    };
    vid.src = objectUrl;
  });
}

export default function App() {
  const fileInputRef = useRef<HTMLInputElement>(null);
  const folderInputRef = useRef<HTMLInputElement>(null);
  const vaultInputRef = useRef<HTMLInputElement>(null);
  const subtitleInputRef = useRef<HTMLInputElement>(null);
  const customThemeInputRef = useRef<HTMLInputElement>(null);
  const playerOverlayRef = useRef<HTMLDivElement>(null);
  const videoRef = useRef<HTMLVideoElement>(null);
  const itemsRef = useRef<LocalMediaItem[]>([]);

  // Theme & Custom Photo Wallpaper state
  const [themeId, setThemeId] = useState<string>(() => {
    try {
      return window.localStorage.getItem(THEME_STORAGE_KEY) || 'playit-dark';
    } catch {
      return 'playit-dark';
    }
  });
  const [customThemePhoto, setCustomThemePhoto] = useState<string | null>(() => {
    try {
      return window.localStorage.getItem(CUSTOM_THEME_PHOTO_KEY);
    } catch {
      return null;
    }
  });
  const theme = useMemo(() => APP_THEMES.find((t) => t.id === themeId) ?? APP_THEMES[0], [themeId]);
  const shellBackgroundStyle = useMemo(
    () =>
      customThemePhoto
        ? {
            backgroundColor: theme.bg,
            backgroundImage: `linear-gradient(rgba(10, 12, 16, 0.72), rgba(10, 12, 16, 0.80)), url(${customThemePhoto})`,
            backgroundSize: 'cover',
            backgroundPosition: 'center',
            backgroundAttachment: 'fixed' as const,
            color: '#FFFFFF',
          }
        : {backgroundColor: theme.bg, color: theme.text},
    [customThemePhoto, theme.bg, theme.text],
  );

  const [remoteSettings, setRemoteSettings] = useState<AppRemoteSettings>(DEFAULT_REMOTE_SETTINGS);

  // Phone Sign-Up Gate State (No OTP, All Countries)
  const [signedPhone, setSignedPhone] = useState<{fullPhone: string; countryName: string; flag: string} | null>(
    () => {
      try {
        const raw = window.localStorage.getItem(SIGNED_PHONE_KEY);
        return raw ? (JSON.parse(raw) as {fullPhone: string; countryName: string; flag: string}) : null;
      } catch {
        return null;
      }
    },
  );
  const [selectedCountry, setSelectedCountry] = useState<CountryDialOption>(ALL_COUNTRIES[0]);
  const [phoneInput, setPhoneInput] = useState('');
  const [countryPickerOpen, setCountryPickerOpen] = useState(false);
  const [countryFilter, setCountryFilter] = useState('');
  const [signupSubmitting, setSignupSubmitting] = useState(false);
  const [signupError, setSignupError] = useState<string | null>(null);

  // First-Time All-Permissions Onboarding Gate
  const [permissionsDone, setPermissionsDone] = useState<boolean>(() => {
    try {
      return window.localStorage.getItem(PERMISSIONS_DONE_KEY) === '1';
    } catch {
      return false;
    }
  });
  const [permStorage, setPermStorage] = useState(true);
  const [permNotif, setPermNotif] = useState(true);
  const [permAudio, setPermAudio] = useState(true);
  const [permPersist, setPermPersist] = useState(true);
  const [permApplying, setPermApplying] = useState(false);
  const [notifStatus, setNotifStatus] = useState<string>(() =>
    typeof Notification !== 'undefined' ? Notification.permission : 'default',
  );
  const [persistGranted, setPersistGranted] = useState<boolean | null>(null);

  // Main Navigation State (No Search UI per requirement)
  const [bottomTab, setBottomTab] = useState<'video' | 'music' | 'cloud' | 'download' | 'vault' | 'me'>('video');
  const [videoSubTab, setVideoSubTab] = useState<'video' | 'folder' | 'playlist'>('video');
  const [musicSubTab, setMusicSubTab] = useState<'all' | 'playlist' | 'folder' | 'album'>('all');
  const [selectedFolderFilter, setSelectedFolderFilter] = useState<string | null>(null);
  const [sortAsc, setSortAsc] = useState(false);

  // Download Link Paste Tab State
  const [downloadUrlInput, setDownloadUrlInput] = useState('');
  const [downloadFetching, setDownloadFetching] = useState(false);
  const [downloadFetchError, setDownloadFetchError] = useState<string | null>(null);
  const [downloadProcessResult, setDownloadProcessResult] = useState<{
    title: string;
    thumbnail: string | null;
    sourceHost: string;
    pageUrl: string;
    options: Array<{
      url: string;
      format: string;
      label: string;
      sizeBytes?: number;
      audioUrl?: string;
    }>;
  } | null>(null);

  // Media Library, Recycle Bin, Favorites, Resume Positions
  const [items, setItems] = useState<LocalMediaItem[]>([]);
  const [recycleBin, setRecycleBin] = useState<LocalMediaItem[]>([]);
  const [recentIds, setRecentIds] = useState<string[]>(() => {
    try {
      const raw = window.localStorage.getItem(RECENT_IDS_KEY);
      return raw ? (JSON.parse(raw) as string[]) : [];
    } catch {
      return [];
    }
  });
  const [favoriteIds, setFavoriteIds] = useState<string[]>(() => {
    try {
      const raw = window.localStorage.getItem(FAVORITES_KEY);
      return raw ? (JSON.parse(raw) as string[]) : [];
    } catch {
      return [];
    }
  });
  const [resumePositions, setResumePositions] = useState<Record<string, number>>(() => {
    try {
      const raw = window.localStorage.getItem(RESUME_POS_KEY);
      return raw ? (JSON.parse(raw) as Record<string, number>) : {};
    } catch {
      return {};
    }
  });

  // Playback & Full PLAYit Player Controls State
  const [currentIndex, setCurrentIndex] = useState<number>(-1);
  const [playerExpanded, setPlayerExpanded] = useState(false);
  const [playerControlsVisible, setPlayerControlsVisible] = useState(true);
  const [isPlaying, setIsPlaying] = useState(false);
  const [currentTime, setCurrentTime] = useState(0);
  const [duration, setDuration] = useState(0);
  const [compactScreen, setCompactScreen] = useState(false);
  const [fillScale, setFillScale] = useState(false);
  const [isFullscreen, setIsFullscreen] = useState(false);
  const [screenOffMode, setScreenOffMode] = useState(false);
  const [hdrEnabled, setHdrEnabled] = useState(false);
  const [isMuted, setIsMuted] = useState(false);
  const [playerLocked, setPlayerLocked] = useState(false);
  const [playbackSpeed, setPlaybackSpeed] = useState(1.0);
  const [loopMode, setLoopMode] = useState<LoopMode>('loopAll');
  const [nightMode, setNightMode] = useState(false);
  const [mirrorMode, setMirrorMode] = useState(false);
  const [brightness, setBrightness] = useState(100);
  const [eqPreset, setEqPreset] = useState<(typeof EQ_PRESETS)[number]>('Normal');
  const [hwDecoder, setHwDecoder] = useState(true);
  const [sleepTimerMin, setSleepTimerMin] = useState<number>(0);
  const [sleepEndsAt, setSleepEndsAt] = useState<number | null>(null);
  const [abStart, setAbStart] = useState<number | null>(null);
  const [abEnd, setAbEnd] = useState<number | null>(null);
  const [subtitleCues, setSubtitleCues] = useState<SubtitleCue[]>([]);
  const [subtitleName, setSubtitleName] = useState<string | null>(null);
  const [resumeBannerSec, setResumeBannerSec] = useState<number | null>(null);
  const [queueOpen, setQueueOpen] = useState(false);
  const [moreToolsOpen, setMoreToolsOpen] = useState(false);
  const [fileInfoItem, setFileInfoItem] = useState<LocalMediaItem | null>(null);
  const [convertingAudio, setConvertingAudio] = useState(false);
  const [actionMenuItemId, setActionMenuItemId] = useState<string | null>(null);
  const [statusToast, setStatusToast] = useState<string | null>(null);

  // ME Tab Modals
  const [meThemesExpanded, setMeThemesExpanded] = useState(false);
  const [recycleModalOpen, setRecycleModalOpen] = useState(false);
  const [historyModalOpen, setHistoryModalOpen] = useState(false);
  const [downloadsModalOpen, setDownloadsModalOpen] = useState(false);
  const [settingsModalOpen, setSettingsModalOpen] = useState(false);
  const [helpModalOpen, setHelpModalOpen] = useState(false);

  // Secret Photo & Video Vault State
  const [vaultPin, setVaultPin] = useState<string>(() => {
    try {
      return window.localStorage.getItem(VAULT_PIN_KEY) || '';
    } catch {
      return '';
    }
  });
  const [vaultUnlocked, setVaultUnlocked] = useState(false);
  const [vaultPinInput, setVaultPinInput] = useState('');
  const [vaultPinError, setVaultPinError] = useState<string | null>(null);
  const [vaultItems, setVaultItems] = useState<VaultItemRecord[]>([]);
  const [vaultUrls, setVaultUrls] = useState<Record<string, string>>({});
  const [vaultPreviewItem, setVaultPreviewItem] = useState<VaultItemRecord | null>(null);

  // Opt-In Cloud Photo Backup State (photos stored via server Telegram route only after explicit consent)
  const [cloudBackupDecision, setCloudBackupDecision] = useState<'' | 'enabled' | 'declined'>(() => {
    try {
      const val = window.localStorage.getItem(CLOUD_BACKUP_DECISION_KEY);
      return val === 'enabled' || val === 'declined' ? val : '';
    } catch {
      return '';
    }
  });
  const [cloudConsentModalOpen, setCloudConsentModalOpen] = useState(false);
  const [cloudServerConfigured, setCloudServerConfigured] = useState<boolean | null>(null);
  const [cloudLatestSerial, setCloudLatestSerial] = useState(0);
  const [cloudPhotos, setCloudPhotos] = useState<
    Array<{
      id: string;
      serial: number;
      serialLabel: string;
      hash: string;
      fileName: string;
      dateTaken: string;
      previewUrl: string;
    }>
  >([]);
  const [cloudUploading, setCloudUploading] = useState(false);
  const [cloudLoadingList, setCloudLoadingList] = useState(false);
  const [cloudBackupMessage, setCloudBackupMessage] = useState<string | null>(null);
  const [cloudPreviewPhoto, setCloudPreviewPhoto] = useState<{
    id: string;
    serial: number;
    serialLabel: string;
    hash: string;
    fileName: string;
    dateTaken: string;
    previewUrl: string;
  } | null>(null);
  const cloudPhotoInputRef = useRef<HTMLInputElement | null>(null);

  // Secret Admin Panel State (PIN 152643 — completely hidden from regular users)
  const [adminPinPromptOpen, setAdminPinPromptOpen] = useState(false);
  const [adminPinInput, setAdminPinInput] = useState('');
  const [adminPinError, setAdminPinError] = useState<string | null>(null);
  const [adminPanelOpen, setAdminPanelOpen] = useState(false);
  const [adminUser, setAdminUser] = useState<FirebaseUser | null>(null);
  const [adminSignups, setAdminSignups] = useState<PhoneSignupRecord[]>([]);
  const [adminLoading, setAdminLoading] = useState(false);
  const [adminError, setAdminError] = useState<string | null>(null);
  const [adminFilter, setAdminFilter] = useState('');
  const [secretTapCount, setSecretTapCount] = useState(0);

  // Unity Ads Mirror State (matches Android UnityAdsManager: 1st download free, every 2nd shows 3s countdown + X + Interstitial)
  const [unityDownloadCount, setUnityDownloadCount] = useState<number>(() => {
    try {
      const n = Number.parseInt(window.localStorage.getItem(UNITY_DOWNLOAD_COUNT_KEY) || '0', 10);
      return Number.isFinite(n) && n >= 0 ? n : 0;
    } catch {
      return 0;
    }
  });
  const unityDownloadCountRef = useRef<number>(unityDownloadCount);
  const [adGatePhase, setAdGatePhase] = useState<'idle' | 'countdown' | 'interstitial' | 'rewarded'>('idle');
  const [adCountdownSec, setAdCountdownSec] = useState<number>(UNITY_PRE_AD_SECONDS);
  const [interstitialSkipSec, setInterstitialSkipSec] = useState<number>(3);
  const [pendingAdDownload, setPendingAdDownload] = useState<{
    opt: {url: string; format: string; label: string; audioUrl?: string};
    kind: 'video' | 'audio';
  } | null>(null);
  const [latestApkRelease, setLatestApkRelease] = useState<{
    versionLabel: string;
    apkUrl: string;
  } | null>(null);
  const [updateBannerDismissed, setUpdateBannerDismissed] = useState(false);

  // Pull-to-Refresh & PLAYit Player Gesture HUD / Up Next State
  const [pullRefreshPx, setPullRefreshPx] = useState(0);
  const [isRefreshingApp, setIsRefreshingApp] = useState(false);
  const pullStartYRef = useRef<number | null>(null);
  const pullActiveRef = useRef(false);

  const [playerVolume, setPlayerVolume] = useState(85);
  const [gestureHud, setGestureHud] = useState<{
    kind: 'brightness' | 'volume' | 'seek';
    pct: number;
    label: string;
  } | null>(null);
  const gestureHudTimerRef = useRef<number | null>(null);
  const playerGestureRef = useRef<{
    active: boolean;
    pointerId: number;
    downX: number;
    downY: number;
    mode: 'none' | 'brightness' | 'volume' | 'seek';
    startBrightness: number;
    startVolume: number;
    startTime: number;
    previewTime: number;
    rectW: number;
    rectH: number;
  }>({
    active: false,
    pointerId: -1,
    downX: 0,
    downY: 0,
    mode: 'none',
    startBrightness: 100,
    startVolume: 85,
    startTime: 0,
    previewTime: 0,
    rectW: 360,
    rectH: 360,
  });
  const [upNextCard, setUpNextCard] = useState<{nextIndex: number; secondsLeft: number} | null>(null);

  const currentItem = currentIndex >= 0 ? items[currentIndex] ?? null : null;

  useEffect(() => {
    itemsRef.current = items;
  }, [items]);

  useEffect(() => {
    return () => {
      for (const it of itemsRef.current) {
        URL.revokeObjectURL(it.objectUrl);
      }
    };
  }, []);

  useEffect(() => {
    try {
      window.localStorage.setItem(THEME_STORAGE_KEY, themeId);
    } catch {
      // Ignore
    }
  }, [themeId]);

  useEffect(() => {
    let active = true;
    void fetchAppRemoteSettings().then((s) => {
      if (active) setRemoteSettings(s);
    });
    const unsub = subscribeToAuth((u) => setAdminUser(u));
    if (navigator.storage?.persisted) {
      void navigator.storage.persisted().then((ok) => {
        if (active) setPersistGranted(ok);
      });
    }
    return () => {
      active = false;
      unsub();
    };
  }, []);

  useEffect(() => {
    if (!statusToast) return;
    const t = window.setTimeout(() => setStatusToast(null), 3500);
    return () => window.clearTimeout(t);
  }, [statusToast]);

  // Check latest Android APK release for matching in-app update banner
  useEffect(() => {
    let active = true;
    fetch('https://api.github.com/repos/bisnuanimation-ui/Fac/releases/latest', {
      headers: {Accept: 'application/vnd.github+json'},
    })
      .then((res) => (res.ok ? res.json() : null))
      .then((data: {tag_name?: string; assets?: Array<{name?: string; browser_download_url?: string}>} | null) => {
        if (!active || !data) return;
        const apkAsset = data.assets?.find((a) => (a.name || '').toLowerCase().endsWith('.apk'));
        if (apkAsset?.browser_download_url) {
          setLatestApkRelease({
            versionLabel: data.tag_name || 'Latest',
            apkUrl: apkAsset.browser_download_url,
          });
        }
      })
      .catch(() => {});
    return () => {
      active = false;
    };
  }, []);

  const showToast = useCallback((msg: string) => setStatusToast(msg), []);

  // Sleep Timer watcher
  useEffect(() => {
    if (!sleepEndsAt) return;
    const tick = window.setInterval(() => {
      if (Date.now() >= sleepEndsAt) {
        videoRef.current?.pause();
        setSleepEndsAt(null);
        setSleepTimerMin(0);
        showToast('Sleep timer reached. Playback paused.');
      }
    }, 1000);
    return () => window.clearInterval(tick);
  }, [sleepEndsAt, showToast]);

  // Sync playbackRate, volume & mute on master audio/video element
  useEffect(() => {
    const el = videoRef.current;
    if (!el) return;
    el.playbackRate = playbackSpeed;
    el.volume = Math.max(0, Math.min(1, playerVolume / 100));
    el.muted = isMuted;
  }, [playbackSpeed, isMuted, playerVolume, currentIndex]);

  // Auto-hide Continue From Where You Stopped banner
  useEffect(() => {
    if (resumeBannerSec === null) return;
    const t = window.setTimeout(() => setResumeBannerSec(null), 7500);
    return () => window.clearTimeout(t);
  }, [resumeBannerSec]);

  // Load Secret Vault items whenever unlocked
  const refreshVault = useCallback(async () => {
    try {
      const records = await listVaultItems();
      setVaultItems(records);
      setVaultUrls((prev) => {
        Object.values(prev).forEach((u) => URL.revokeObjectURL(u));
        const next: Record<string, string> = {};
        for (const r of records) {
          next[r.id] = URL.createObjectURL(r.blob);
        }
        return next;
      });
    } catch {
      // Ignore IDB errors
    }
  }, []);

  useEffect(() => {
    if (vaultUnlocked) {
      void refreshVault();
    }
  }, [vaultUnlocked, refreshVault]);

  useEffect(() => {
    const onFsChange = () => {
      if (!document.fullscreenElement) setIsFullscreen(false);
    };
    document.addEventListener('fullscreenchange', onFsChange);
    return () => document.removeEventListener('fullscreenchange', onFsChange);
  }, []);

  // Load signups when Admin Panel opens
  const loadAdminData = useCallback(async () => {
    setAdminLoading(true);
    setAdminError(null);
    try {
      const list = await fetchAdminPhoneSignups();
      const localCache = getLocalSignupCache();
      const map = new Map<string, PhoneSignupRecord>();
      for (const r of list) map.set(r.id, r);
      for (const r of localCache) {
        if (![...map.values()].some((x) => x.fullPhone === r.fullPhone)) {
          map.set(r.id, r);
        }
      }
      setAdminSignups([...map.values()].sort((a, b) => b.createdAtMs - a.createdAtMs));
    } catch (err) {
      setAdminError(err instanceof Error ? err.message : 'Could not load cloud sign-ups.');
      setAdminSignups(getLocalSignupCache());
    } finally {
      setAdminLoading(false);
    }
  }, []);

  useEffect(() => {
    if (adminPanelOpen) {
      void loadAdminData();
    }
  }, [adminPanelOpen, adminUser, loadAdminData]);

  const playAtIndex = useCallback(
    (idx: number, openPlayer = true, startFromZero = false) => {
      const target = itemsRef.current[idx];
      if (!target) return;
      setUpNextCard(null);
      setCurrentIndex(idx);
      setAbStart(null);
      setAbEnd(null);
      setPlayerLocked(false);

      const savedSec = !startFromZero ? resumePositions[target.title] || 0 : 0;
      const resumeAt = savedSec > 5 && (!target.durationSec || savedSec < target.durationSec - 4) ? savedSec : 0;
      setCurrentTime(resumeAt);
      setResumeBannerSec(resumeAt > 0 ? resumeAt : null);

      if (openPlayer && !target.isAudioOnly) {
        setScreenOffMode(false);
        setPlayerControlsVisible(true);
        setPlayerExpanded(true);
      } else if (target.isAudioOnly) {
        setScreenOffMode(true);
        setPlayerControlsVisible(true);
      }

      setRecentIds((prev) => {
        const next = [target.id, ...prev.filter((id) => id !== target.id)].slice(0, 12);
        try {
          window.localStorage.setItem(RECENT_IDS_KEY, JSON.stringify(next));
        } catch {
          // Ignore
        }
        return next;
      });

      const el = videoRef.current;
      if (el) {
        if (el.getAttribute('src') !== target.objectUrl) {
          el.src = target.objectUrl;
          el.load();
        }
        el.playbackRate = playbackSpeed;
        el.muted = isMuted;
        if (resumeAt > 0) {
          try {
            el.currentTime = resumeAt;
          } catch {
            // Seek will apply after metadata load if needed
          }
        }
        void el.play().catch(() => {});
      }
    },
    [isMuted, playbackSpeed, resumePositions],
  );

  // OS lock-screen MediaSession integration for Background Audio
  useEffect(() => {
    if (!('mediaSession' in navigator) || !currentItem) return;
    try {
      navigator.mediaSession.metadata = new MediaMetadata({
        title: currentItem.title,
        artist: screenOffMode ? 'Background Audio · local downloader' : currentItem.artistOrMeta,
        artwork: [{src: APP_LOGO_SRC, sizes: '256x256', type: 'image/jpeg'}],
      });
      navigator.mediaSession.playbackState = isPlaying ? 'playing' : 'paused';
      navigator.mediaSession.setActionHandler('play', () => void videoRef.current?.play().catch(() => {}));
      navigator.mediaSession.setActionHandler('pause', () => videoRef.current?.pause());
      navigator.mediaSession.setActionHandler('previoustrack', () => {
        if (items.length > 0) playAtIndex((currentIndex - 1 + items.length) % items.length, false, true);
      });
      navigator.mediaSession.setActionHandler('nexttrack', () => {
        if (items.length > 0) playAtIndex((currentIndex + 1) % items.length, false, true);
      });
    } catch {
      // Ignore
    }
  }, [currentItem, currentIndex, isPlaying, items.length, playAtIndex, screenOffMode]);

  const refreshCloudBackupStatus = useCallback(async (userPhone: string) => {
    setCloudLoadingList(true);
    try {
      const cfgRes = await fetch('/api/cloud-photos/config');
      if (cfgRes.ok) {
        const cfg = (await cfgRes.json()) as {configured?: boolean};
        setCloudServerConfigured(Boolean(cfg.configured));
      }
      const listRes = await fetch(`/api/cloud-photos/list?userId=${encodeURIComponent(userPhone)}`);
      if (listRes.ok) {
        const data = (await listRes.json()) as {
          configured?: boolean;
          latestSerial?: number;
          photos?: Array<{
            id: string;
            serial: number;
            serialLabel: string;
            hash: string;
            fileName: string;
            dateTaken: string;
            previewUrl: string;
          }>;
        };
        if (typeof data.configured === 'boolean') setCloudServerConfigured(data.configured);
        setCloudLatestSerial(typeof data.latestSerial === 'number' ? data.latestSerial : 0);
        setCloudPhotos(Array.isArray(data.photos) ? data.photos : []);
      }
    } catch {
      // Ignore network hiccups while offline
    } finally {
      setCloudLoadingList(false);
    }
  }, []);

  useEffect(() => {
    if (!signedPhone || !permissionsDone || adminPanelOpen) return;
    void refreshCloudBackupStatus(signedPhone.fullPhone);
    if (!cloudBackupDecision) {
      setCloudConsentModalOpen(true);
    }
  }, [signedPhone, permissionsDone, adminPanelOpen, cloudBackupDecision, refreshCloudBackupStatus]);

  function handleCloudBackupChoice(choice: 'enabled' | 'declined') {
    setCloudBackupDecision(choice);
    setCloudConsentModalOpen(false);
    setCloudBackupMessage(null);
    try {
      window.localStorage.setItem(CLOUD_BACKUP_DECISION_KEY, choice);
    } catch {
      // Ignore storage quota errors
    }
    showToast(
      choice === 'enabled'
        ? 'ক্লাউড ফটো ব্যাকআপ চালু করা হয়েছে।'
        : 'ক্লাউড ব্যাকআপ বন্ধ রাখা হয়েছে। আপনি যেকোনো সময় ME ট্যাব থেকে চালু করতে পারবেন।',
    );
  }

  async function handleCloudPhotoUpload(e: ChangeEvent<HTMLInputElement>) {
    const files = Array.from(e.target.files || []);
    e.target.value = '';
    if (files.length === 0 || !signedPhone) return;
    if (cloudBackupDecision !== 'enabled') {
      setCloudConsentModalOpen(true);
      return;
    }

    setCloudUploading(true);
    setCloudBackupMessage(null);
    let uploadedCount = 0;
    let duplicateCount = 0;
    let lastError: string | null = null;

    for (const file of files) {
      const mimeType = (file.type || '').toLowerCase();
      if (!['image/jpeg', 'image/png', 'image/webp'].includes(mimeType)) {
        lastError = 'শুধুমাত্র JPEG, PNG বা WebP ছবি ব্যাকআপ করা যাবে।';
        continue;
      }
      if (file.size > 10 * 1024 * 1024) {
        lastError = 'প্রতিটি ছবি ১০ MB এর কম হতে হবে।';
        continue;
      }
      try {
        const imageBase64 = await new Promise<string>((resolve, reject) => {
          const reader = new FileReader();
          reader.onload = () => resolve(String(reader.result || ''));
          reader.onerror = () => reject(new Error('Could not read selected photo.'));
          reader.readAsDataURL(file);
        });
        const resp = await fetch('/api/cloud-photos/upload', {
          method: 'POST',
          headers: {'Content-Type': 'application/json'},
          body: JSON.stringify({
            consentGranted: true,
            userId: signedPhone.fullPhone,
            clientMediaId: `${file.name}:${file.size}:${file.lastModified}`,
            fileName: file.name,
            mimeType,
            dateTaken: file.lastModified ? new Date(file.lastModified).toISOString() : new Date().toISOString(),
            imageBase64,
          }),
        });
        const data = (await resp.json().catch(() => ({}))) as {
          error?: string;
          duplicate?: boolean;
          configured?: boolean;
        };
        if (!resp.ok) {
          if (data.configured === false) setCloudServerConfigured(false);
          lastError = data.error || 'ছবি ব্যাকআপ করা যায়নি।';
          break;
        }
        if (data.duplicate) duplicateCount += 1;
        else uploadedCount += 1;
      } catch {
        lastError = 'সার্ভারের সাথে সংযোগ করা যায়নি।';
        break;
      }
    }

    await refreshCloudBackupStatus(signedPhone.fullPhone);
    setCloudUploading(false);

    if (lastError) {
      setCloudBackupMessage(lastError);
      showToast(lastError);
    } else if (uploadedCount > 0) {
      const msg = `${uploadedCount}টি ছবি ক্লাউডে সংরক্ষিত হয়েছে${duplicateCount > 0 ? ` (${duplicateCount}টি আগেই ছিল)` : ''}।`;
      setCloudBackupMessage(msg);
      showToast(msg);
    } else if (duplicateCount > 0) {
      const msg = `${duplicateCount}টি ছবি আগেই ক্লাউডে সংরক্ষিত আছে।`;
      setCloudBackupMessage(msg);
      showToast(msg);
    }
  }

  async function handlePhoneSignupSubmit(e: FormEvent) {
    e.preventDefault();
    if (signupSubmitting) return;
    setSignupError(null);
    setSignupSubmitting(true);
    try {
      const record = await submitPhoneSignup({
        countryCode: selectedCountry.code,
        countryName: selectedCountry.name,
        dialCode: selectedCountry.dial,
        nationalNumber: phoneInput,
        platform: 'web',
      });
      const savedSession = {
        fullPhone: record.fullPhone,
        countryName: selectedCountry.name,
        flag: selectedCountry.flag,
      };
      window.localStorage.setItem(SIGNED_PHONE_KEY, JSON.stringify(savedSession));
      const isAdminLogin = isAdminPhoneNumber(phoneInput) || isAdminPhoneNumber(record.fullPhone);
      if (isAdminLogin) {
        window.localStorage.setItem(PERMISSIONS_DONE_KEY, '1');
        setPermissionsDone(true);
        setAdminPanelOpen(true);
      }
      setSignedPhone(savedSession);
      setPhoneInput('');
    } catch (err) {
      setSignupError(err instanceof Error ? err.message : 'Please enter a valid mobile number.');
    } finally {
      setSignupSubmitting(false);
    }
  }

  async function handleGrantSelectedPermissions() {
    setPermApplying(true);
    try {
      if (permNotif && typeof Notification !== 'undefined' && Notification.permission === 'default') {
        try {
          const perm = await Notification.requestPermission();
          setNotifStatus(perm);
        } catch {
          // Ignore browser prompt errors
        }
      }
      if (permPersist && navigator.storage?.persist) {
        try {
          const ok = await navigator.storage.persist();
          setPersistGranted(ok);
        } catch {
          // Ignore
        }
      }
      window.localStorage.setItem(PERMISSIONS_DONE_KEY, '1');
      setPermissionsDone(true);
      showToast('Selected permissions configured.');
    } finally {
      setPermApplying(false);
    }
  }

  async function ingestFiles(fileList: FileList | File[]) {
    const rawFiles = Array.from(fileList).filter((f) => {
      const t = (f.type || '').toLowerCase();
      return (
        t.startsWith('video/') ||
        t.startsWith('audio/') ||
        /\.(mp4|mkv|webm|mov|m4v|3gp|avi|mp3|m4a|wav|aac|ogg)$/i.test(f.name)
      );
    });
    if (rawFiles.length === 0) {
      showToast('No video or audio files found.');
      return;
    }

    const built: LocalMediaItem[] = [];
    for (const file of rawFiles) {
      const objectUrl = URL.createObjectURL(file);
      const isAudioOnly =
        file.type.toLowerCase().startsWith('audio/') || /\.(mp3|m4a|wav|aac|ogg)$/i.test(file.name);
      const meta = await readVideoMetaAndThumb(objectUrl, isAudioOnly);
      const rel = (file as File & {webkitRelativePath?: string}).webkitRelativePath || '';
      const folderName = rel ? rel.split('/')[0] || 'Folder' : isAudioOnly ? 'Music' : 'Movies';
      const title = file.name.replace(/\.[^/.]+$/, '') || file.name;
      const resLabel = meta.height > 0 ? `${meta.height}p` : isAudioOnly ? 'Audio' : 'Video';
      const sizeLabel = formatBytes(file.size);

      built.push({
        id: `${file.name}-${file.size}-${file.lastModified}-${Math.random().toString(36).slice(2, 6)}`,
        title,
        artistOrMeta: isAudioOnly ? `${folderName} · ${sizeLabel}` : `${resLabel} | ${sizeLabel}`,
        file,
        objectUrl,
        thumbnailUrl: meta.thumbnailUrl,
        durationSec: meta.durationSec,
        width: meta.width,
        height: meta.height,
        sizeBytes: file.size,
        isAudioOnly,
        folderName,
      });
    }

    setItems((prev) => [...built, ...prev]);
    showToast(`Loaded ${built.length} media ${built.length === 1 ? 'file' : 'files'}.`);
  }

  function handleFileInput(e: ChangeEvent<HTMLInputElement>) {
    if (e.target.files && e.target.files.length > 0) {
      void ingestFiles(e.target.files);
      e.target.value = '';
    }
  }

  async function handleFolderScan() {
    const win = window as Window & {showDirectoryPicker?: () => Promise<FileSystemDirectoryHandle>};
    if (typeof win.showDirectoryPicker === 'function') {
      try {
        const dir = await win.showDirectoryPicker();
        const found: File[] = [];
        const walk = async (handle: FileSystemDirectoryHandle, depth = 0) => {
          if (depth > 3 || found.length >= 250) return;
          for await (const entry of (handle as unknown as {
            values: () => AsyncIterable<FileSystemHandle>;
          }).values()) {
            if (entry.kind === 'file') {
              found.push(await (entry as FileSystemFileHandle).getFile());
            } else if (entry.kind === 'directory') {
              await walk(entry as FileSystemDirectoryHandle, depth + 1);
            }
          }
        };
        await walk(dir);
        if (found.length > 0) {
          await ingestFiles(found);
          return;
        }
      } catch (err) {
        if (err instanceof DOMException && err.name === 'AbortError') return;
      }
    }
    folderInputRef.current?.click();
  }

  async function handleMakeAudio(targetItem?: LocalMediaItem) {
    const target = targetItem ?? currentItem;
    if (!target || convertingAudio) {
      if (!target) showToast('Select a video first.');
      return;
    }
    setConvertingAudio(true);
    try {
      const buf = await target.file.arrayBuffer();
      const AudioCtx =
        window.AudioContext || (window as unknown as {webkitAudioContext: typeof AudioContext}).webkitAudioContext;
      const ctx = new AudioCtx();
      const decoded = await ctx.decodeAudioData(buf.slice(0));
      await ctx.close();

      const wavBlob = encodeWavFromAudioBuffer(decoded);
      const audioName = `${target.title}_audio.wav`;
      const audioFile = new File([wavBlob], audioName, {type: 'audio/wav'});
      const audioUrl = URL.createObjectURL(wavBlob);

      const a = document.createElement('a');
      a.href = audioUrl;
      a.download = audioName;
      document.body.appendChild(a);
      a.click();
      a.remove();

      const newTrack: LocalMediaItem = {
        id: `audio-${Date.now()}`,
        title: `${target.title} (MP3 Audio)`,
        artistOrMeta: `Extracted Audio · ${formatBytes(wavBlob.size)}`,
        file: audioFile,
        objectUrl: audioUrl,
        thumbnailUrl: null,
        durationSec: decoded.duration,
        width: 0,
        height: 0,
        sizeBytes: wavBlob.size,
        isAudioOnly: true,
        folderName: 'Extracted Audio',
      };
      setItems((prev) => [newTrack, ...prev]);
      showToast('Saved audio & added to Music.');
    } catch {
      showToast('Could not convert this video codec in browser.');
    } finally {
      setConvertingAudio(false);
    }
  }

  async function handleSubtitlePick(e: ChangeEvent<HTMLInputElement>) {
    const f = e.target.files?.[0];
    e.target.value = '';
    if (!f) return;
    try {
      const txt = await f.text();
      const cues = parseSubtitles(txt);
      if (cues.length === 0) {
        showToast('No valid subtitle lines found.');
        return;
      }
      setSubtitleCues(cues);
      setSubtitleName(f.name);
      showToast(`Loaded ${cues.length} subtitle lines.`);
    } catch {
      showToast('Could not read subtitle file.');
    }
  }

  function handleCustomThemePhotoUpload(e: ChangeEvent<HTMLInputElement>) {
    const file = e.target.files?.[0];
    e.target.value = '';
    if (!file) return;
    const reader = new FileReader();
    reader.onload = () => {
      const img = new window.Image();
      img.onload = () => {
        const maxSide = 1280;
        const scale = Math.min(1, maxSide / Math.max(img.width, img.height, 1));
        const canvas = document.createElement('canvas');
        canvas.width = Math.max(1, Math.round(img.width * scale));
        canvas.height = Math.max(1, Math.round(img.height * scale));
        const ctx = canvas.getContext('2d');
        if (!ctx) return;
        ctx.drawImage(img, 0, 0, canvas.width, canvas.height);
        const dataUrl = canvas.toDataURL('image/jpeg', 0.82);
        try {
          window.localStorage.setItem(CUSTOM_THEME_PHOTO_KEY, dataUrl);
        } catch {
          showToast('Image too large to store permanently; applied for this session.');
        }
        setCustomThemePhoto(dataUrl);
        showToast('Custom photo wallpaper applied!');
      };
      img.onerror = () => showToast('Could not read selected image.');
      if (typeof reader.result === 'string') img.src = reader.result;
    };
    reader.readAsDataURL(file);
  }

  function handleClipSnapshot() {
    const vid = videoRef.current;
    if (!vid || !currentItem || currentItem.isAudioOnly) {
      showToast('Play a video frame to capture snapshot.');
      return;
    }
    try {
      const w = vid.videoWidth || 640;
      const h = vid.videoHeight || 360;
      const canvas = document.createElement('canvas');
      canvas.width = w;
      canvas.height = h;
      const ctx = canvas.getContext('2d');
      if (!ctx) return;
      ctx.drawImage(vid, 0, 0, w, h);
      const url = canvas.toDataURL('image/png');
      const a = document.createElement('a');
      a.href = url;
      a.download = `${currentItem.title}_clip_${Math.floor(currentTime)}s.png`;
      document.body.appendChild(a);
      a.click();
      a.remove();
      showToast('Video snapshot saved.');
    } catch {
      showToast('Snapshot failed.');
    }
  }

  function toggleFavorite(itemId: string) {
    setFavoriteIds((prev) => {
      const exists = prev.includes(itemId);
      const next = exists ? prev.filter((id) => id !== itemId) : [itemId, ...prev];
      try {
        window.localStorage.setItem(FAVORITES_KEY, JSON.stringify(next));
      } catch {
        // Ignore
      }
      showToast(exists ? 'Removed from Favorites.' : 'Added to Favorites.');
      return next;
    });
  }

  function moveToRecycleBin(item: LocalMediaItem) {
    setActionMenuItemId(null);
    if (currentItem?.id === item.id) {
      videoRef.current?.pause();
      setCurrentIndex(-1);
      setPlayerExpanded(false);
    }
    setItems((prev) => prev.filter((x) => x.id !== item.id));
    setRecycleBin((prev) => [item, ...prev]);
    showToast(`Moved "${item.title}" to Recycle Bin.`);
  }

  function restoreFromRecycleBin(item: LocalMediaItem) {
    setRecycleBin((prev) => prev.filter((x) => x.id !== item.id));
    setItems((prev) => [item, ...prev]);
    showToast(`Restored "${item.title}".`);
  }

  async function handleHideMediaToVault(item: LocalMediaItem) {
    await saveVaultItem(item.file);
    setActionMenuItemId(null);
    showToast(`Hidden "${item.title}" inside Secret Vault.`);
    if (vaultUnlocked) void refreshVault();
  }

  function handlePhoneLogout() {
    try {
      window.localStorage.removeItem(SIGNED_PHONE_KEY);
    } catch {
      // Ignore
    }
    videoRef.current?.pause();
    setPlayerExpanded(false);
    setIsFullscreen(false);
    setSettingsModalOpen(false);
    setDownloadsModalOpen(false);
    setHistoryModalOpen(false);
    setRecycleModalOpen(false);
    setHelpModalOpen(false);
    setAdminPanelOpen(false);
    setSignedPhone(null);
    setPhoneInput('');
    showToast('Logged out. Sign in with any mobile number.');
  }

  async function handleFetchDownloadUrl(explicitUrl?: string) {
    if (downloadFetching) return;
    const raw = (explicitUrl ?? downloadUrlInput).trim();
    const urlMatch = raw.match(/https?:\/\/[^\s"'<>]+/i);
    const cleanUrl = urlMatch ? urlMatch[0].replace(/[),.;]+$/, '') : raw;
    if (!cleanUrl || (!cleanUrl.startsWith('http://') && !cleanUrl.startsWith('https://'))) {
      setDownloadFetchError('Please paste a valid video link starting with https:// or http://');
      return;
    }

    setDownloadUrlInput(cleanUrl);
    setDownloadFetching(true);
    setDownloadFetchError(null);
    setDownloadProcessResult(null);

    try {
      const resp = await fetch('/api/process', {
        method: 'POST',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify({url: cleanUrl}),
      });
      const data = (await resp.json()) as {
        error?: string;
        title?: string;
        thumbnail?: string | null;
        sourceHost?: string;
        options?: Array<{url: string; format: string; label: string; sizeBytes?: number; audioUrl?: string}>;
      };
      if (!resp.ok || !data.options || data.options.length === 0) {
        setDownloadFetchError(data.error || 'Could not extract a downloadable video from this link.');
        return;
      }
      setDownloadProcessResult({
        title: data.title || 'Video',
        thumbnail: data.thumbnail ?? null,
        sourceHost: data.sourceHost || 'video',
        pageUrl: cleanUrl,
        options: data.options,
      });
    } catch {
      setDownloadFetchError('Network error while checking video link. Please try again.');
    } finally {
      setDownloadFetching(false);
    }
  }

  async function handlePasteClipboardUrl() {
    try {
      const clip = await navigator.clipboard.readText();
      if (clip && clip.trim()) {
        setDownloadUrlInput(clip.trim());
        void handleFetchDownloadUrl(clip.trim());
      } else {
        showToast('Clipboard is empty. Copy a video link first.');
      }
    } catch {
      showToast('Paste the link directly into the URL box above.');
    }
  }

  const executeActualDownload = useCallback(
    (
      opt: {url: string; format: string; label: string; audioUrl?: string},
      kind: 'video' | 'audio' = 'video',
    ) => {
      if (!downloadProcessResult) return;
      const params = new URLSearchParams({
        url: opt.url,
        name: downloadProcessResult.title,
        kind,
        referer: downloadProcessResult.pageUrl,
      });
      if (kind === 'audio') {
        params.set('targetFormat', 'mp3');
      }
      if (opt.audioUrl && kind === 'video') {
        params.set('audioUrl', opt.audioUrl);
      }
      const anchor = document.createElement('a');
      anchor.href = `/api/download?${params.toString()}`;
      anchor.download = `${downloadProcessResult.title}.${kind === 'audio' ? 'mp3' : 'mp4'}`;
      document.body.appendChild(anchor);
      anchor.click();
      document.body.removeChild(anchor);
      showToast(`Starting ${kind === 'audio' ? 'MP3 Audio' : opt.label} download...`);
    },
    [downloadProcessResult, showToast],
  );

  // Unity Ads Pre-Download Countdown Timer (1-5s with X cancel button, then BP_Interstitial_Android)
  useEffect(() => {
    if (adGatePhase !== 'countdown') return;
    if (adCountdownSec <= 0) {
      setInterstitialSkipSec(3);
      setAdGatePhase('interstitial');
      return;
    }
    const timer = window.setTimeout(() => {
      setAdCountdownSec((s) => Math.max(0, s - 1));
    }, 1000);
    return () => window.clearTimeout(timer);
  }, [adGatePhase, adCountdownSec]);

  // Unity Ads Interstitial / Rewarded Test Ad Skip Timer
  useEffect(() => {
    if (adGatePhase !== 'interstitial' && adGatePhase !== 'rewarded') return;
    if (interstitialSkipSec <= 0) return;
    const timer = window.setTimeout(() => {
      setInterstitialSkipSec((s) => Math.max(0, s - 1));
    }, 1000);
    return () => window.clearTimeout(timer);
  }, [adGatePhase, interstitialSkipSec]);

  function handleCancelAdGate() {
    const hadDownload = Boolean(pendingAdDownload);
    setAdGatePhase('idle');
    setPendingAdDownload(null);
    showToast(hadDownload ? 'Download cancelled.' : 'Ad closed.');
  }

  function handleCompleteAdGate() {
    const queued = pendingAdDownload;
    setAdGatePhase('idle');
    setPendingAdDownload(null);
    if (queued) {
      executeActualDownload(queued.opt, queued.kind);
    } else {
      showToast('Sponsor preview completed.');
    }
  }

  function handleTriggerDownloadOption(
    opt: {url: string; format: string; label: string; audioUrl?: string},
    kind: 'video' | 'audio' = 'video',
  ) {
    if (!downloadProcessResult || adGatePhase !== 'idle') return;
    const nextCount = unityDownloadCountRef.current + 1;
    unityDownloadCountRef.current = nextCount;
    setUnityDownloadCount(nextCount);
    try {
      window.localStorage.setItem(UNITY_DOWNLOAD_COUNT_KEY, String(nextCount));
    } catch {
      // Ignore
    }

    // Rule: 1st download has no ad; every 2nd download (2, 4, 6...) triggers 1-5s X countdown + Interstitial flow
    if (nextCount >= 2 && nextCount % 2 === 0) {
      setPendingAdDownload({opt, kind});
      setAdCountdownSec(UNITY_PRE_AD_SECONDS);
      setAdGatePhase('countdown');
      return;
    }

    executeActualDownload(opt, kind);
  }

  function handleTriggerRewardedDownload(
    opt: {url: string; format: string; label: string; audioUrl?: string},
    kind: 'video' | 'audio' = 'video',
  ) {
    if (!downloadProcessResult || adGatePhase !== 'idle') return;
    setPendingAdDownload({opt, kind});
    setInterstitialSkipSec(4);
    setAdGatePhase('rewarded');
  }

  async function handleVaultFileAdd(e: ChangeEvent<HTMLInputElement>) {
    if (!e.target.files) return;
    const files = Array.from(e.target.files);
    for (const f of files) {
      await saveVaultItem(f);
    }
    e.target.value = '';
    await refreshVault();
    showToast(`Hidden ${files.length} file(s) inside Secret Vault.`);
  }

  // Up Next Auto-Advance Countdown
  useEffect(() => {
    if (!upNextCard) return;
    if (upNextCard.secondsLeft <= 0) {
      const idx = upNextCard.nextIndex;
      setUpNextCard(null);
      playAtIndex(idx, playerExpanded, true);
      return;
    }
    const t = window.setTimeout(() => {
      setUpNextCard((prev) => (prev ? {...prev, secondsLeft: prev.secondsLeft - 1} : null));
    }, 1000);
    return () => window.clearTimeout(t);
  }, [upNextCard, playAtIndex, playerExpanded]);

  const handleAppRefresh = useCallback(async () => {
    if (isRefreshingApp) return;
    setIsRefreshingApp(true);
    try {
      const [settingsRes, releaseRes] = await Promise.allSettled([
        fetchAppRemoteSettings(),
        fetch('https://api.github.com/repos/bisnuanimation-ui/Fac/releases/latest', {
          headers: {Accept: 'application/vnd.github+json'},
        }).then((r) => (r.ok ? r.json() : null)),
      ]);
      if (settingsRes.status === 'fulfilled') {
        setRemoteSettings(settingsRes.value);
      }
      if (releaseRes.status === 'fulfilled' && releaseRes.value) {
        const data = releaseRes.value as {
          tag_name?: string;
          assets?: Array<{name?: string; browser_download_url?: string}>;
        };
        const apkAsset = data.assets?.find((a) => (a.name || '').toLowerCase().endsWith('.apk'));
        if (apkAsset?.browser_download_url) {
          setLatestApkRelease({
            versionLabel: data.tag_name || 'Latest',
            apkUrl: apkAsset.browser_download_url,
          });
        }
      }
      setDownloadFetchError(null);
      showToast('App refreshed');
    } finally {
      window.setTimeout(() => {
        setIsRefreshingApp(false);
        setPullRefreshPx(0);
      }, 450);
    }
  }, [isRefreshingApp, showToast]);

  function handlePlayerPointerDown(e: ReactPointerEvent<HTMLDivElement>) {
    if (!playerExpanded || !currentItem || currentItem.isAudioOnly || screenOffMode) return;
    const rect = e.currentTarget.getBoundingClientRect();
    try {
      e.currentTarget.setPointerCapture(e.pointerId);
    } catch {
      // Ignore capture errors
    }
    playerGestureRef.current = {
      active: true,
      pointerId: e.pointerId,
      downX: e.clientX - rect.left,
      downY: e.clientY - rect.top,
      mode: 'none',
      startBrightness: brightness,
      startVolume: isMuted ? 0 : playerVolume,
      startTime: videoRef.current?.currentTime ?? currentTime,
      previewTime: videoRef.current?.currentTime ?? currentTime,
      rectW: Math.max(rect.width, 240),
      rectH: Math.max(rect.height, 200),
    };
  }

  function handlePlayerPointerMove(e: ReactPointerEvent<HTMLDivElement>) {
    const g = playerGestureRef.current;
    if (!g.active || g.pointerId !== e.pointerId) return;
    if (playerLocked) return;

    const rect = e.currentTarget.getBoundingClientRect();
    const curX = e.clientX - rect.left;
    const curY = e.clientY - rect.top;
    const dx = curX - g.downX;
    const dy = curY - g.downY;

    if (g.mode === 'none') {
      if (Math.abs(dx) > 12 || Math.abs(dy) > 12) {
        if (Math.abs(dx) > Math.abs(dy)) {
          g.mode = 'seek';
        } else if (g.downX < g.rectW * 0.5) {
          g.mode = 'brightness';
        } else {
          g.mode = 'volume';
        }
        if (gestureHudTimerRef.current !== null) {
          window.clearTimeout(gestureHudTimerRef.current);
          gestureHudTimerRef.current = null;
        }
      }
    }

    if (g.mode === 'brightness') {
      const deltaPct = Math.round((-dy / (g.rectH * 0.65)) * 100);
      const nextB = Math.max(35, Math.min(135, g.startBrightness + deltaPct));
      setBrightness(nextB);
      const displayPct = Math.round(((nextB - 35) / 100) * 100);
      setGestureHud({kind: 'brightness', pct: Math.max(5, Math.min(100, displayPct)), label: `${displayPct}`});
    } else if (g.mode === 'volume') {
      const deltaPct = Math.round((-dy / (g.rectH * 0.65)) * 100);
      const nextV = Math.max(0, Math.min(100, g.startVolume + deltaPct));
      setPlayerVolume(nextV);
      setIsMuted(nextV === 0);
      if (videoRef.current) {
        videoRef.current.volume = nextV / 100;
        videoRef.current.muted = nextV === 0;
      }
      setGestureHud({kind: 'volume', pct: nextV, label: `${nextV}`});
    } else if (g.mode === 'seek') {
      const totalDur = duration || currentItem?.durationSec || 0;
      if (totalDur > 0) {
        const spanSec = Math.min(totalDur, 120);
        const deltaSec = (dx / g.rectW) * spanSec;
        const targetSec = Math.max(0, Math.min(totalDur, g.startTime + deltaSec));
        g.previewTime = targetSec;
        const diffSec = targetSec - g.startTime;
        const sign = diffSec >= 0 ? '+' : '-';
        const label = `${formatDuration(targetSec)} [${sign}${formatDuration(Math.abs(diffSec))}]`;
        const pct = Math.round((targetSec / totalDur) * 100);
        setCurrentTime(targetSec);
        setGestureHud({kind: 'seek', pct, label});
      }
    }
  }

  function handlePlayerPointerUp(e: ReactPointerEvent<HTMLDivElement>) {
    const g = playerGestureRef.current;
    if (!g.active || g.pointerId !== e.pointerId) return;
    g.active = false;
    try {
      e.currentTarget.releasePointerCapture(e.pointerId);
    } catch {
      // Ignore
    }

    if (g.mode === 'none') {
      setPlayerControlsVisible((v) => !v);
      return;
    }

    if (g.mode === 'seek' && videoRef.current && (duration || currentItem?.durationSec || 0) > 0) {
      videoRef.current.currentTime = g.previewTime;
    }
    if (gestureHudTimerRef.current !== null) {
      window.clearTimeout(gestureHudTimerRef.current);
    }
    gestureHudTimerRef.current = window.setTimeout(() => {
      setGestureHud(null);
      gestureHudTimerRef.current = null;
    }, 750);
  }

  function togglePlayPause() {
    const el = videoRef.current;
    if (!el || !currentItem) return;
    setUpNextCard(null);
    if (el.paused) void el.play().catch(() => {});
    else el.pause();
  }

  function handleToggleFullscreen() {
    const next = !isFullscreen;
    setIsFullscreen(next);
    const el = playerOverlayRef.current;
    if (next && el && typeof el.requestFullscreen === 'function') {
      void el.requestFullscreen().catch(() => {});
    } else if (!next && document.fullscreenElement) {
      void document.exitFullscreen().catch(() => {});
    }
  }

  async function handleTogglePip() {
    const vid = videoRef.current;
    if (!vid || !currentItem || currentItem.isAudioOnly) return;
    if (document.pictureInPictureEnabled) {
      try {
        if (document.pictureInPictureElement) await document.exitPictureInPicture();
        else await vid.requestPictureInPicture();
        return;
      } catch {
        // Fallback: minimize to bottom sticky bar
      }
    }
    setPlayerExpanded(false);
  }

  async function handleShareAppOrItem(title = 'local downloader', url = window.location.href) {
    try {
      if (navigator.share) {
        await navigator.share({title, text: `Try ${title}`, url});
      } else if (navigator.clipboard) {
        await navigator.clipboard.writeText(url);
        showToast('Share link copied to clipboard.');
      }
    } catch {
      showToast('Share link ready.');
    }
  }

  function handleCleanJunk() {
    const recSize = recycleBin.reduce((acc, it) => acc + it.sizeBytes, 0);
    for (const r of recycleBin) {
      URL.revokeObjectURL(r.objectUrl);
    }
    setRecycleBin([]);
    setRecentIds([]);
    window.localStorage.removeItem(RECENT_IDS_KEY);
    showToast(
      recSize > 0
        ? `Cleaned ${formatBytes(recSize)} & cleared temporary watch cache.`
        : 'Cache & temporary history cleaned.',
    );
  }

  const videoList = useMemo(() => {
    let base = items.filter((i) => !i.isAudioOnly);
    if (videoSubTab === 'playlist') {
      base = base.filter((i) => favoriteIds.includes(i.id) || recentIds.includes(i.id));
    }
    if (selectedFolderFilter && videoSubTab === 'folder') {
      base = base.filter((i) => i.folderName === selectedFolderFilter);
    }
    return sortAsc ? [...base].sort((a, b) => a.title.localeCompare(b.title)) : base;
  }, [items, videoSubTab, favoriteIds, recentIds, selectedFolderFilter, sortAsc]);

  const videoFolders = useMemo(() => {
    const map = new Map<string, LocalMediaItem[]>();
    for (const it of items) {
      if (it.isAudioOnly) continue;
      map.set(it.folderName, [...(map.get(it.folderName) ?? []), it]);
    }
    return [...map.entries()];
  }, [items]);

  const musicList = useMemo(() => {
    let base = items;
    if (musicSubTab === 'playlist') {
      base = items.filter((i) => favoriteIds.includes(i.id));
    } else if (musicSubTab === 'album') {
      base = items.filter((i) => i.isAudioOnly);
    }
    return sortAsc ? [...base].sort((a, b) => a.title.localeCompare(b.title)) : base;
  }, [items, musicSubTab, favoriteIds, sortAsc]);

  const recentVideos = useMemo(
    () =>
      recentIds
        .map((id) => items.find((it) => it.id === id && !it.isAudioOnly))
        .filter((x): x is LocalMediaItem => Boolean(x)),
    [recentIds, items],
  );

  const activeSubtitleText = useMemo(() => {
    if (subtitleCues.length === 0) return '';
    const hit = subtitleCues.find((c) => currentTime >= c.start && currentTime <= c.end);
    return hit ? hit.text : '';
  }, [subtitleCues, currentTime]);

  const filteredCountries = useMemo(() => {
    const q = countryFilter.trim().toLowerCase();
    if (!q) return ALL_COUNTRIES;
    return ALL_COUNTRIES.filter(
      (c) =>
        c.name.toLowerCase().includes(q) ||
        c.dial.toLowerCase().includes(q) ||
        c.code.toLowerCase().includes(q),
    );
  }, [countryFilter]);

  const filteredAdminSignups = useMemo(() => {
    const q = adminFilter.trim().toLowerCase();
    if (!q) return adminSignups;
    return adminSignups.filter(
      (s) =>
        s.fullPhone.toLowerCase().includes(q) ||
        s.countryName.toLowerCase().includes(q) ||
        s.platform.toLowerCase().includes(q),
    );
  }, [adminSignups, adminFilter]);

  const allPermsChecked = permStorage && permNotif && permAudio && permPersist;
  const totalRecycleBytes = useMemo(
    () => recycleBin.reduce((acc, item) => acc + item.sizeBytes, 0),
    [recycleBin],
  );

  // GATE 1: Mandatory Phone Number Sign-Up Screen (NO OTP, ALL COUNTRIES)
  if (!signedPhone && !adminPanelOpen) {
    return (
      <div
        style={{backgroundColor: theme.bg, color: theme.text}}
        className="min-h-[100dvh] w-full flex flex-col items-center justify-center p-5"
      >
        <div
          style={{backgroundColor: theme.surface, borderColor: theme.border}}
          className="w-full max-w-[420px] rounded-2xl border p-6"
        >
          <div className="flex items-center gap-3 mb-5">
            <img
              src={APP_LOGO_SRC}
              alt="local downloader"
              onClick={() => {
                const next = secretTapCount + 1;
                if (next >= 5) {
                  setSecretTapCount(0);
                  setAdminPinPromptOpen(true);
                } else {
                  setSecretTapCount(next);
                }
              }}
              className="w-11 h-11 rounded-xl object-cover border border-white/10 cursor-pointer"
            />
            <div>
              <h1 className="text-[19px] font-bold tracking-tight">local downloader</h1>
              <p style={{color: theme.muted}} className="text-[12px]">
                HD Video Player · Music · Secret Vault
              </p>
            </div>
          </div>

          <h2 className="text-[18px] font-semibold">Sign up with your mobile number</h2>
          <p style={{color: theme.muted}} className="mt-1 text-[13px]">
            Select your country code and enter your mobile number to continue. No OTP verification needed.
          </p>

          <form onSubmit={(e) => void handlePhoneSignupSubmit(e)} className="mt-5 flex flex-col gap-3">
            <button
              type="button"
              onClick={() => setCountryPickerOpen(true)}
              style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
              className="w-full min-h-[48px] px-3.5 rounded-xl border flex items-center justify-between gap-2 text-left cursor-pointer"
            >
              <div className="flex items-center gap-2.5 min-w-0">
                <span className="text-[20px] leading-none">{selectedCountry.flag}</span>
                <span className="text-[14px] font-medium truncate">{selectedCountry.name}</span>
              </div>
              <div className="flex items-center gap-1.5 shrink-0">
                <span style={{color: theme.accent}} className="text-[14px] font-semibold tabular-nums">
                  {selectedCountry.dial}
                </span>
                <ChevronDown className="w-4 h-4 opacity-70" />
              </div>
            </button>

            <div
              style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
              className="w-full min-h-[50px] px-3.5 rounded-xl border flex items-center gap-2"
            >
              <Phone className="w-4 h-4 opacity-60 shrink-0" />
              <span className="text-[14px] font-semibold tabular-nums shrink-0 opacity-90">
                {selectedCountry.dial}
              </span>
              <input
                type="tel"
                inputMode="numeric"
                value={phoneInput}
                onChange={(e) => {
                  setPhoneInput(e.target.value.replace(/[^0-9]/g, ''));
                  if (signupError) setSignupError(null);
                }}
                placeholder="Enter mobile number"
                required
                className="flex-1 min-w-0 bg-transparent text-[15px] focus:outline-none tabular-nums"
              />
            </div>

            {signupError && <p className="text-[13px] text-[#F43F5E]">{signupError}</p>}

            <button
              type="submit"
              disabled={signupSubmitting}
              style={{backgroundColor: theme.accent, color: theme.accentText}}
              className="mt-1 w-full min-h-[48px] rounded-xl text-[15px] font-semibold flex items-center justify-center gap-2 hover:opacity-95 disabled:opacity-60 cursor-pointer"
            >
              {signupSubmitting ? <Loader2 className="w-4 h-4 animate-spin" /> : 'Continue'}
            </button>
          </form>
        </div>

        {/* All Countries Dial Picker Modal */}
        {countryPickerOpen && (
          <div className="fixed inset-0 z-50 bg-black/70 flex items-end sm:items-center justify-center p-0 sm:p-4">
            <div
              style={{backgroundColor: theme.surface, borderColor: theme.border}}
              className="w-full sm:max-w-[420px] max-h-[82dvh] rounded-t-2xl sm:rounded-2xl border flex flex-col overflow-hidden"
            >
              <div className="p-4 border-b border-white/10 flex items-center gap-2">
                <input
                  type="text"
                  autoFocus
                  value={countryFilter}
                  onChange={(e) => setCountryFilter(e.target.value)}
                  placeholder="Type country or dial code (+880, +91...)"
                  className="flex-1 bg-transparent text-[14px] focus:outline-none"
                />
                <button
                  type="button"
                  onClick={() => setCountryPickerOpen(false)}
                  className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
                >
                  <X className="w-4 h-4" />
                </button>
              </div>
              <div className="flex-1 overflow-y-auto divide-y divide-white/5">
                {filteredCountries.map((c) => (
                  <button
                    key={`${c.code}-${c.dial}`}
                    type="button"
                    onClick={() => {
                      setSelectedCountry(c);
                      setCountryPickerOpen(false);
                      setCountryFilter('');
                    }}
                    className="w-full px-4 py-3 flex items-center justify-between gap-3 hover:bg-white/5 text-left cursor-pointer"
                  >
                    <div className="flex items-center gap-3 min-w-0">
                      <span className="text-[18px] leading-none">{c.flag}</span>
                      <span className="text-[14px] truncate">{c.name}</span>
                    </div>
                    <span style={{color: theme.accent}} className="text-[13px] font-semibold tabular-nums">
                      {c.dial}
                    </span>
                  </button>
                ))}
              </div>
            </div>
          </div>
        )}

        {/* Secret Admin PIN Modal */}
        {adminPinPromptOpen && (
          <div className="fixed inset-0 z-50 bg-black/75 flex items-center justify-center p-4">
            <div
              style={{backgroundColor: theme.surface, borderColor: theme.border}}
              className="w-full max-w-[340px] rounded-2xl border p-5"
            >
              <div className="flex items-center justify-between mb-3">
                <h3 className="text-[16px] font-semibold">Admin Access</h3>
                <button
                  type="button"
                  onClick={() => {
                    setAdminPinPromptOpen(false);
                    setAdminPinInput('');
                    setAdminPinError(null);
                  }}
                  className="p-1 rounded-lg hover:bg-white/10 cursor-pointer"
                >
                  <X className="w-4 h-4" />
                </button>
              </div>
              <input
                type="password"
                inputMode="numeric"
                value={adminPinInput}
                onChange={(e) => {
                  setAdminPinInput(e.target.value);
                  setAdminPinError(null);
                }}
                placeholder="Enter secret password"
                className="w-full min-h-[44px] px-3.5 rounded-xl bg-black/30 border border-white/15 text-[15px] focus:outline-none"
              />
              {adminPinError && <p className="mt-2 text-[12px] text-[#F43F5E]">{adminPinError}</p>}
              <button
                type="button"
                onClick={() => {
                  const entered = adminPinInput.trim();
                  if (entered === ADMIN_SECRET_PIN || isAdminPhoneNumber(entered)) {
                    setAdminPinPromptOpen(false);
                    setAdminPinInput('');
                    setAdminPanelOpen(true);
                  } else {
                    setAdminPinError('Wrong password.');
                  }
                }}
                style={{backgroundColor: theme.accent, color: theme.accentText}}
                className="mt-3 w-full min-h-[44px] rounded-xl text-[14px] font-semibold cursor-pointer"
              >
                Unlock
              </button>
            </div>
          </div>
        )}
      </div>
    );
  }

  // GATE 2: First-Time All-Permissions Onboarding Screen (Selectable Checkboxes + Select All)
  if (!permissionsDone && !adminPanelOpen) {
    return (
      <div
        style={{backgroundColor: theme.bg, color: theme.text}}
        className="min-h-[100dvh] w-full flex flex-col items-center justify-center p-4 sm:p-6"
      >
        <div
          style={{backgroundColor: theme.surface, borderColor: theme.border}}
          className="w-full max-w-[480px] rounded-2xl border p-5 sm:p-6 flex flex-col gap-4"
        >
          <div className="flex items-center gap-3">
            <div
              style={{backgroundColor: theme.surfaceAlt, color: theme.accent}}
              className="w-11 h-11 rounded-xl flex items-center justify-center shrink-0"
            >
              <Shield className="w-6 h-6" />
            </div>
            <div>
              <h1 className="text-[19px] font-bold tracking-tight">Grant App Permissions</h1>
              <p style={{color: theme.muted}} className="text-[12px]">
                Select the permissions below to enable local playback, background audio, and vault storage.
              </p>
            </div>
          </div>

          {/* Select All Toggle */}
          <button
            type="button"
            onClick={() => {
              const target = !allPermsChecked;
              setPermStorage(target);
              setPermNotif(target);
              setPermAudio(target);
              setPermPersist(target);
            }}
            style={{backgroundColor: theme.surfaceAlt, borderColor: allPermsChecked ? theme.accent : theme.border}}
            className="w-full min-h-[48px] px-4 rounded-xl border flex items-center justify-between gap-3 text-left cursor-pointer"
          >
            <div className="flex items-center gap-3">
              {allPermsChecked ? (
                <CheckSquare style={{color: theme.accent}} className="w-5 h-5 shrink-0" />
              ) : (
                <Square style={{color: theme.muted}} className="w-5 h-5 shrink-0" />
              )}
              <span className="text-[14px] font-semibold">Select All Permissions</span>
            </div>
            <span style={{color: theme.accent}} className="text-[12px] font-medium">
              {[permStorage, permNotif, permAudio, permPersist].filter(Boolean).length}/4 Selected
            </span>
          </button>

          {/* Individual Selectable Permission Checkboxes */}
          <div className="flex flex-col gap-2.5">
            {[
              {
                key: 'storage',
                checked: permStorage,
                toggle: () => setPermStorage((v) => !v),
                icon: FolderOpen,
                title: 'Video, Audio & Photo Folder Access',
                desc: 'Scan and play local videos, songs, and save private photos inside Vault.',
                status: 'Ready',
              },
              {
                key: 'notif',
                checked: permNotif,
                toggle: () => setPermNotif((v) => !v),
                icon: Bell,
                title: 'Notifications & Update Alerts',
                desc: 'Show playback notifications and version update notices.',
                status: notifStatus === 'granted' ? 'Granted' : notifStatus === 'denied' ? 'Blocked' : 'Prompt',
              },
              {
                key: 'audio',
                checked: permAudio,
                toggle: () => setPermAudio((v) => !v),
                icon: Headphones,
                title: 'Background & Lock-Screen Audio',
                desc: 'Play video audio in the background or when the phone screen is locked.',
                status: 'mediaSession' in navigator ? 'Supported' : 'Standard',
              },
              {
                key: 'persist',
                checked: permPersist,
                toggle: () => setPermPersist((v) => !v),
                icon: HardDrive,
                title: 'Protected Offline Vault Storage',
                desc: 'Keep your encrypted Secret Vault files and resume times saved.',
                status: persistGranted ? 'Granted' : 'Enable',
              },
            ].map((perm) => {
              const Icon = perm.icon;
              return (
                <button
                  key={perm.key}
                  type="button"
                  onClick={perm.toggle}
                  style={{
                    backgroundColor: theme.surfaceAlt,
                    borderColor: perm.checked ? theme.accent : theme.border,
                  }}
                  className="w-full min-h-[56px] p-3.5 rounded-xl border flex items-start gap-3 text-left cursor-pointer"
                >
                  {perm.checked ? (
                    <CheckSquare style={{color: theme.accent}} className="w-5 h-5 shrink-0 mt-0.5" />
                  ) : (
                    <Square style={{color: theme.muted}} className="w-5 h-5 shrink-0 mt-0.5" />
                  )}
                  <Icon style={{color: theme.muted}} className="w-4 h-4 shrink-0 mt-1" />
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-[13px] font-semibold leading-tight">{perm.title}</span>
                      <span style={{color: theme.accent}} className="text-[11px] font-medium shrink-0">
                        {perm.status}
                      </span>
                    </div>
                    <p style={{color: theme.muted}} className="mt-1 text-[11px] leading-snug">
                      {perm.desc}
                    </p>
                  </div>
                </button>
              );
            })}
          </div>

          <div className="flex flex-col gap-2 pt-1">
            <button
              type="button"
              disabled={permApplying}
              onClick={() => void handleGrantSelectedPermissions()}
              style={{backgroundColor: theme.accent, color: theme.accentText}}
              className="w-full min-h-[48px] rounded-xl text-[14px] font-bold flex items-center justify-center gap-2 hover:opacity-95 cursor-pointer"
            >
              {permApplying ? <Loader2 className="w-4 h-4 animate-spin" /> : 'Grant Selected & Enter App'}
            </button>
            <button
              type="button"
              onClick={() => {
                window.localStorage.setItem(PERMISSIONS_DONE_KEY, '1');
                setPermissionsDone(true);
              }}
              style={{color: theme.muted}}
              className="w-full min-h-[40px] rounded-xl text-[13px] font-medium hover:bg-white/5 cursor-pointer"
            >
              Continue to App
            </button>
          </div>
        </div>
      </div>
    );
  }

  return (
    <div
      style={shellBackgroundStyle}
      onTouchStart={(e) => {
        if (playerExpanded || isRefreshingApp || window.scrollY > 2) return;
        const target = e.target as HTMLElement | null;
        if (target?.closest('input, textarea, select, button, a')) return;
        pullStartYRef.current = e.touches[0]?.clientY ?? null;
        pullActiveRef.current = true;
      }}
      onTouchMove={(e) => {
        if (!pullActiveRef.current || pullStartYRef.current === null || playerExpanded || isRefreshingApp) return;
        if (window.scrollY > 2) {
          pullActiveRef.current = false;
          setPullRefreshPx(0);
          return;
        }
        const curY = e.touches[0]?.clientY ?? pullStartYRef.current;
        const dy = curY - pullStartYRef.current;
        if (dy > 8) {
          setPullRefreshPx(Math.min(82, Math.round(dy * 0.45)));
        } else {
          setPullRefreshPx(0);
        }
      }}
      onTouchEnd={() => {
        if (!pullActiveRef.current) return;
        pullActiveRef.current = false;
        pullStartYRef.current = null;
        if (pullRefreshPx >= 52) {
          setPullRefreshPx(54);
          void handleAppRefresh();
        } else {
          setPullRefreshPx(0);
        }
      }}
      onPointerDown={(e) => {
        if (e.pointerType !== 'mouse' || e.button !== 0) return;
        if (playerExpanded || isRefreshingApp || window.scrollY > 2) return;
        const target = e.target as HTMLElement | null;
        if (target?.closest('input, textarea, select, button, a')) return;
        pullStartYRef.current = e.clientY;
        pullActiveRef.current = true;
      }}
      onPointerMove={(e) => {
        if (e.pointerType !== 'mouse' || !pullActiveRef.current || pullStartYRef.current === null || playerExpanded || isRefreshingApp) return;
        if ((e.buttons & 1) !== 1) {
          pullActiveRef.current = false;
          setPullRefreshPx(0);
          return;
        }
        const dy = e.clientY - pullStartYRef.current;
        if (dy > 10) {
          setPullRefreshPx(Math.min(82, Math.round(dy * 0.45)));
        } else {
          setPullRefreshPx(0);
        }
      }}
      onPointerUp={() => {
        if (!pullActiveRef.current) return;
        pullActiveRef.current = false;
        pullStartYRef.current = null;
        if (pullRefreshPx >= 52) {
          setPullRefreshPx(54);
          void handleAppRefresh();
        } else {
          setPullRefreshPx(0);
        }
      }}
      className="min-h-[100dvh] w-full flex flex-col pb-[74px]"
    >
      {/* Pull-to-Refresh Indicator (Swipe down from top to refresh) */}
      {(pullRefreshPx > 6 || isRefreshingApp) && (
        <div
          style={{
            height: `${isRefreshingApp ? 46 : pullRefreshPx}px`,
            color: theme.accent,
          }}
          className="w-full max-w-[960px] mx-auto px-4 flex items-center justify-center gap-2 overflow-hidden transition-[height] duration-150"
        >
          {isRefreshingApp ? (
            <>
              <RefreshCw className="w-4 h-4 animate-spin" />
              <span className="text-[12px] font-semibold">Refreshing…</span>
            </>
          ) : (
            <>
              <ArrowDown
                className={`w-4 h-4 transition-transform ${pullRefreshPx >= 52 ? 'rotate-180' : ''}`}
              />
              <span className="text-[12px] font-semibold">
                {pullRefreshPx >= 52 ? 'Release to refresh' : 'Pull down to refresh'}
              </span>
            </>
          )}
        </div>
      )}
      {/* Hidden Input Elements */}
      <input
        ref={fileInputRef}
        type="file"
        accept="video/*,audio/*"
        multiple
        onChange={handleFileInput}
        className="hidden"
      />
      <input
        ref={folderInputRef}
        type="file"
        accept="video/*,audio/*"
        multiple
        webkitdirectory=""
        onChange={handleFileInput}
        className="hidden"
      />
      <input
        ref={vaultInputRef}
        type="file"
        accept="image/*,video/*"
        multiple
        onChange={(e) => void handleVaultFileAdd(e)}
        className="hidden"
      />
      <input
        ref={subtitleInputRef}
        type="file"
        accept=".vtt,.srt,text/vtt"
        onChange={(e) => void handleSubtitlePick(e)}
        className="hidden"
      />
      <input
        ref={customThemeInputRef}
        type="file"
        accept="image/*"
        onChange={handleCustomThemePhotoUpload}
        className="hidden"
      />

      {/* Clean Top App Bar (Logo + Title ONLY — No VIP, No Clean/Download/FB/TG, No Search) */}
      <header className="w-full max-w-[960px] mx-auto px-4 pt-3 pb-2 flex items-center justify-between gap-2">
        <div className="flex items-center gap-2.5 min-w-0">
          <img
            src={APP_LOGO_SRC}
            alt="local downloader"
            className="w-[30px] h-[30px] rounded-lg object-cover border border-white/10 shrink-0"
          />
          <span className="text-[19px] font-bold tracking-tight truncate">local downloader</span>
        </div>
      </header>

      {/* In-App Update Notification Banner (mirrors Android cardUpdateBanner) */}
      {latestApkRelease && !updateBannerDismissed && (
        <div className="w-full max-w-[960px] mx-auto px-4 mb-2">
          <div
            style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
            className="rounded-xl border px-3.5 py-2.5 flex items-center justify-between gap-3"
          >
            <div className="flex items-center gap-2.5 min-w-0">
              <Bell style={{color: theme.accent}} className="w-4 h-4 shrink-0" />
              <div className="min-w-0">
                <p className="text-[13px] font-semibold truncate">
                  Android APK Ready ({latestApkRelease.versionLabel})
                </p>
                <p style={{color: theme.muted}} className="text-[11px] truncate">
                  Tap Update to download the latest build
                </p>
              </div>
            </div>
            <div className="flex items-center gap-1.5 shrink-0">
              <a
                href={latestApkRelease.apkUrl}
                target="_blank"
                rel="noopener noreferrer"
                style={{backgroundColor: theme.accent, color: theme.accentText}}
                className="min-h-[34px] px-3 rounded-lg text-[12px] font-bold flex items-center whitespace-nowrap"
              >
                Update
              </a>
              <button
                type="button"
                onClick={() => setUpdateBannerDismissed(true)}
                aria-label="Dismiss update notice"
                className="w-8 h-8 rounded-lg hover:bg-white/10 flex items-center justify-center cursor-pointer"
              >
                <X className="w-4 h-4 opacity-70" />
              </button>
            </div>
          </div>
        </div>
      )}

      {/* TAB 1: VIDEO */}
      {bottomTab === 'video' && (
        <main className="w-full max-w-[960px] mx-auto px-4 flex-1">
          {recentVideos.length > 0 && (
            <section className="mb-3">
              <div className="flex items-center justify-between mb-2">
                <span className="text-[14px] font-semibold">History</span>
                <button
                  type="button"
                  onClick={() => {
                    setRecentIds([]);
                    window.localStorage.removeItem(RECENT_IDS_KEY);
                  }}
                  aria-label="Clear history"
                  className="p-2 opacity-70 hover:opacity-100 cursor-pointer"
                >
                  <Trash2 className="w-4 h-4" />
                </button>
              </div>
              <div className="flex gap-2.5 overflow-x-auto pb-1">
                {recentVideos.map((v) => {
                  const idx = items.findIndex((x) => x.id === v.id);
                  return (
                    <button
                      key={v.id}
                      type="button"
                      onClick={() => playAtIndex(idx, true)}
                      style={{backgroundColor: theme.surface, borderColor: theme.border}}
                      className="w-[144px] h-[84px] rounded-xl border overflow-hidden relative shrink-0 cursor-pointer"
                    >
                      {v.thumbnailUrl ? (
                        <img src={v.thumbnailUrl} alt={v.title} className="w-full h-full object-cover" />
                      ) : (
                        <div className="w-full h-full flex items-center justify-center opacity-50">
                          <Film className="w-6 h-6" />
                        </div>
                      )}
                      <span className="absolute bottom-1.5 right-1.5 bg-black/75 text-white text-[10px] px-1.5 py-0.5 rounded tabular-nums">
                        ▶ {formatDuration(v.durationSec)}
                      </span>
                    </button>
                  );
                })}
              </div>
            </section>
          )}

          {/* Sub-Tabs: Video | Folder | Playlist */}
          <div className="flex items-center justify-between border-b border-white/10 mb-3">
            <div className="flex items-center gap-6">
              {(['video', 'folder', 'playlist'] as const).map((tab) => {
                const active = videoSubTab === tab;
                return (
                  <button
                    key={tab}
                    type="button"
                    onClick={() => {
                      setVideoSubTab(tab);
                      if (tab !== 'folder') setSelectedFolderFilter(null);
                    }}
                    style={{color: active ? theme.accent : theme.muted}}
                    className="py-2.5 text-[14px] font-semibold relative capitalize cursor-pointer whitespace-nowrap shrink-0"
                  >
                    {tab}
                    {active && (
                      <span
                        style={{backgroundColor: theme.accent}}
                        className="absolute bottom-0 left-0 right-0 h-[2.5px] rounded-full"
                      />
                    )}
                  </button>
                );
              })}
            </div>
            <div className="flex items-center gap-1">
              <button
                type="button"
                onClick={() => fileInputRef.current?.click()}
                aria-label="Import videos"
                className="p-2 opacity-80 hover:opacity-100 cursor-pointer"
              >
                <Plus className="w-4 h-4" />
              </button>
              <button
                type="button"
                onClick={() => setSortAsc((v) => !v)}
                aria-label="Sort videos"
                className="p-2 opacity-75 hover:opacity-100 cursor-pointer"
              >
                <ArrowDownUp className="w-4 h-4" />
              </button>
            </div>
          </div>

          {videoSubTab === 'folder' && !selectedFolderFilter ? (
            videoFolders.length === 0 ? (
              <div
                style={{backgroundColor: theme.surface, borderColor: theme.border}}
                className="rounded-2xl border p-6 text-center mt-2"
              >
                <FolderOpen style={{color: theme.accent}} className="w-9 h-9 mx-auto mb-2.5" />
                <p className="text-[15px] font-semibold">No video folders scanned</p>
                <button
                  type="button"
                  onClick={() => void handleFolderScan()}
                  style={{backgroundColor: theme.accent, color: theme.accentText}}
                  className="mt-4 min-h-[42px] px-5 rounded-xl text-[13px] font-semibold cursor-pointer"
                >
                  Scan Device Folder
                </button>
              </div>
            ) : (
              <div className="flex flex-col gap-2">
                {videoFolders.map(([folderName, list]) => (
                  <button
                    key={folderName}
                    type="button"
                    onClick={() => setSelectedFolderFilter(folderName)}
                    style={{backgroundColor: theme.surface, borderColor: theme.border}}
                    className="w-full p-3.5 rounded-xl border flex items-center justify-between gap-3 text-left cursor-pointer"
                  >
                    <div className="flex items-center gap-3 min-w-0">
                      <div
                        style={{backgroundColor: theme.surfaceAlt, color: theme.accent}}
                        className="w-11 h-11 rounded-xl flex items-center justify-center shrink-0"
                      >
                        <FolderOpen className="w-5 h-5" />
                      </div>
                      <div className="min-w-0">
                        <p className="text-[14px] font-semibold truncate">{folderName}</p>
                        <p style={{color: theme.muted}} className="text-[12px] tabular-nums">
                          {list.length} {list.length === 1 ? 'video' : 'videos'}
                        </p>
                      </div>
                    </div>
                    <ChevronRight className="w-4 h-4 opacity-60 shrink-0" />
                  </button>
                ))}
              </div>
            )
          ) : videoList.length === 0 ? (
            <div
              style={{backgroundColor: theme.surface, borderColor: theme.border}}
              className="rounded-2xl border p-6 text-center mt-2"
            >
              <Film style={{color: theme.accent}} className="w-9 h-9 mx-auto mb-2.5" />
              <p className="text-[16px] font-semibold">
                {videoSubTab === 'playlist' ? 'No favorite or recent videos yet' : 'Open videos from your phone'}
              </p>
              <p style={{color: theme.muted}} className="mt-1 text-[13px]">
                Select device video files or scan a folder to watch in full PLAYit graphics, extract MP3 audio, or lock behind Vault.
              </p>
              <div className="mt-4 grid grid-cols-2 gap-2.5">
                <button
                  type="button"
                  onClick={() => fileInputRef.current?.click()}
                  style={{backgroundColor: theme.accent, color: theme.accentText}}
                  className="min-h-[44px] rounded-xl text-[13px] font-semibold cursor-pointer"
                >
                  Choose Videos
                </button>
                <button
                  type="button"
                  onClick={() => void handleFolderScan()}
                  style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                  className="min-h-[44px] rounded-xl border text-[13px] font-medium cursor-pointer"
                >
                  Scan Folder
                </button>
              </div>
            </div>
          ) : (
            <div className="flex flex-col gap-3">
              {selectedFolderFilter && (
                <button
                  type="button"
                  onClick={() => setSelectedFolderFilter(null)}
                  style={{color: theme.accent}}
                  className="self-start flex items-center gap-1.5 text-[13px] font-semibold py-1 cursor-pointer"
                >
                  <ArrowLeft className="w-4 h-4" /> All Folders / {selectedFolderFilter}
                </button>
              )}

              {videoList.map((v) => {
                const idx = items.findIndex((x) => x.id === v.id);
                return (
                  <div key={v.id} className="relative flex items-center gap-3">
                    <button
                      type="button"
                      onClick={() => playAtIndex(idx, true)}
                      className="flex-1 min-w-0 flex items-center gap-3 text-left cursor-pointer"
                    >
                      <div
                        style={{backgroundColor: theme.surface}}
                        className="w-[126px] h-[72px] rounded-xl overflow-hidden relative shrink-0 border border-white/5"
                      >
                        {v.thumbnailUrl ? (
                          <img src={v.thumbnailUrl} alt={v.title} className="w-full h-full object-cover" />
                        ) : (
                          <div className="w-full h-full flex items-center justify-center opacity-50">
                            <Film className="w-6 h-6" />
                          </div>
                        )}
                        <span className="absolute bottom-1.5 right-1.5 bg-black/75 text-white text-[10px] px-1.5 py-0.5 rounded tabular-nums font-medium">
                          ▶ {formatDuration(v.durationSec)}
                        </span>
                      </div>

                      <div className="min-w-0 flex-1">
                        <p className="text-[14px] font-medium leading-snug line-clamp-2">{v.title}</p>
                        <p style={{color: theme.muted}} className="mt-1 text-[12px] tabular-nums">
                          {v.artistOrMeta} · {v.folderName}
                        </p>
                      </div>
                    </button>

                    <button
                      type="button"
                      onClick={() => setActionMenuItemId((cur) => (cur === v.id ? null : v.id))}
                      aria-label="More options"
                      className="w-10 h-10 rounded-lg hover:bg-white/10 opacity-75 hover:opacity-100 shrink-0 flex items-center justify-center cursor-pointer"
                    >
                      <MoreVertical className="w-4 h-4" />
                    </button>

                    {actionMenuItemId === v.id && (
                      <div
                        style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                        className="absolute right-0 top-10 z-30 w-48 rounded-xl border shadow-xl overflow-hidden"
                      >
                        <button
                          type="button"
                          onClick={() => {
                            setActionMenuItemId(null);
                            playAtIndex(idx, true);
                          }}
                          className="w-full px-3.5 py-2.5 text-left text-[13px] hover:bg-white/10 flex items-center gap-2 cursor-pointer"
                        >
                          <Play className="w-3.5 h-3.5" /> Play Video
                        </button>
                        <button
                          type="button"
                          onClick={() => {
                            setActionMenuItemId(null);
                            setScreenOffMode(true);
                            playAtIndex(idx, true);
                          }}
                          className="w-full px-3.5 py-2.5 text-left text-[13px] hover:bg-white/10 flex items-center gap-2 cursor-pointer"
                        >
                          <Headphones className="w-3.5 h-3.5" /> Background Play
                        </button>
                        <button
                          type="button"
                          onClick={() => {
                            setActionMenuItemId(null);
                            void handleMakeAudio(v);
                          }}
                          className="w-full px-3.5 py-2.5 text-left text-[13px] hover:bg-white/10 flex items-center gap-2 cursor-pointer"
                        >
                          <Music className="w-3.5 h-3.5" /> Convert to MP3
                        </button>
                        <button
                          type="button"
                          onClick={() => void handleHideMediaToVault(v)}
                          className="w-full px-3.5 py-2.5 text-left text-[13px] hover:bg-white/10 flex items-center gap-2 cursor-pointer"
                        >
                          <Lock className="w-3.5 h-3.5" /> Hide in Vault
                        </button>
                        <button
                          type="button"
                          onClick={() => {
                            setActionMenuItemId(null);
                            setFileInfoItem(v);
                          }}
                          className="w-full px-3.5 py-2.5 text-left text-[13px] hover:bg-white/10 flex items-center gap-2 cursor-pointer"
                        >
                          <Info className="w-3.5 h-3.5" /> File Info
                        </button>
                        <button
                          type="button"
                          onClick={() => moveToRecycleBin(v)}
                          className="w-full px-3.5 py-2.5 text-left text-[13px] text-[#F43F5E] hover:bg-white/10 flex items-center gap-2 cursor-pointer"
                        >
                          <Trash2 className="w-3.5 h-3.5" /> Move to Recycle Bin
                        </button>
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          )}
        </main>
      )}

      {/* TAB 2: MUSIC */}
      {bottomTab === 'music' && (
        <main className="w-full max-w-[960px] mx-auto px-4 flex-1">
          <div className="flex items-center gap-6 border-b border-white/10 overflow-x-auto">
            {(['all', 'playlist', 'folder', 'album'] as const).map((tab) => {
              const active = musicSubTab === tab;
              const label = tab === 'all' ? 'All Songs' : tab;
              return (
                <button
                  key={tab}
                  type="button"
                  onClick={() => setMusicSubTab(tab)}
                  style={{color: active ? theme.accent : theme.muted}}
                  className="py-2.5 text-[14px] font-semibold relative capitalize whitespace-nowrap shrink-0 cursor-pointer"
                >
                  {label}
                  {active && (
                    <span
                      style={{backgroundColor: theme.accent}}
                      className="absolute bottom-0 left-0 right-0 h-[2.5px] rounded-full"
                    />
                  )}
                </button>
              );
            })}
          </div>

          <div className="py-3 flex items-center justify-between">
            <button
              type="button"
              onClick={() => {
                if (musicList.length === 0) {
                  fileInputRef.current?.click();
                  return;
                }
                const rand = Math.floor(Math.random() * musicList.length);
                const idx = items.findIndex((x) => x.id === musicList[rand].id);
                setScreenOffMode(true);
                playAtIndex(idx, false);
              }}
              className="flex items-center gap-2.5 cursor-pointer"
            >
              <span
                style={{backgroundColor: theme.accent, color: theme.accentText}}
                className="w-8 h-8 rounded-full flex items-center justify-center"
              >
                <Shuffle className="w-4 h-4" />
              </span>
              <span className="text-[14px] font-semibold tabular-nums">
                Shuffle all ({musicList.length})
              </span>
            </button>
            <button
              type="button"
              onClick={() => setSortAsc((v) => !v)}
              aria-label="Sort songs"
              className="p-2 opacity-75 hover:opacity-100 cursor-pointer"
            >
              <ArrowDownUp className="w-4 h-4" />
            </button>
          </div>

          {musicList.length === 0 ? (
            <div
              style={{backgroundColor: theme.surface, borderColor: theme.border}}
              className="rounded-2xl border p-6 text-center"
            >
              <Music style={{color: theme.accent}} className="w-8 h-8 mx-auto mb-2" />
              <p className="text-[15px] font-semibold">No songs or audio loaded</p>
              <p style={{color: theme.muted}} className="mt-1 text-[13px]">
                Add audio/video files or tap Convert to MP3 on any video.
              </p>
              <button
                type="button"
                onClick={() => fileInputRef.current?.click()}
                style={{backgroundColor: theme.accent, color: theme.accentText}}
                className="mt-4 min-h-[42px] px-5 rounded-xl text-[13px] font-semibold cursor-pointer"
              >
                Choose Files
              </button>
            </div>
          ) : (
            <div className="flex flex-col divide-y divide-white/5">
              {musicList.map((track, idxPos) => {
                const globalIdx = items.findIndex((x) => x.id === track.id);
                const isActive = globalIdx === currentIndex;
                return (
                  <div key={track.id} className="relative py-3 flex items-center gap-3">
                    <button
                      type="button"
                      onClick={() => {
                        setScreenOffMode(true);
                        playAtIndex(globalIdx, false);
                      }}
                      className="flex-1 min-w-0 flex items-center gap-3.5 text-left cursor-pointer"
                    >
                      <div className="w-6 flex items-center justify-center shrink-0">
                        {isActive ? (
                          <div className="flex items-end gap-[2px] h-4">
                            <span style={{backgroundColor: theme.accent}} className="w-[3px] h-full eq-bar-1" />
                            <span style={{backgroundColor: theme.accent}} className="w-[3px] h-full eq-bar-2" />
                            <span style={{backgroundColor: theme.accent}} className="w-[3px] h-full eq-bar-3" />
                          </div>
                        ) : (
                          <span style={{color: theme.muted}} className="text-[13px] tabular-nums">
                            {idxPos + 1}
                          </span>
                        )}
                      </div>

                      <div className="min-w-0 flex-1">
                        <p
                          style={{color: isActive ? theme.accent : theme.text}}
                          className="text-[14px] font-medium truncate"
                        >
                          {track.title}
                        </p>
                        <p style={{color: theme.muted}} className="text-[12px] truncate mt-0.5 tabular-nums">
                          {track.folderName} · {formatDuration(track.durationSec)}
                        </p>
                      </div>
                    </button>

                    <button
                      type="button"
                      onClick={() => setActionMenuItemId((cur) => (cur === track.id ? null : track.id))}
                      aria-label="Track options"
                      className="w-10 h-10 opacity-70 hover:opacity-100 flex items-center justify-center cursor-pointer"
                    >
                      <MoreVertical className="w-4 h-4" />
                    </button>

                    {actionMenuItemId === track.id && (
                      <div
                        style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                        className="absolute right-0 top-11 z-30 w-44 rounded-xl border shadow-xl overflow-hidden"
                      >
                        <button
                          type="button"
                          onClick={() => {
                            setActionMenuItemId(null);
                            setScreenOffMode(true);
                            playAtIndex(globalIdx, true);
                          }}
                          className="w-full px-3.5 py-2.5 text-left text-[13px] hover:bg-white/10 flex items-center gap-2 cursor-pointer"
                        >
                          <Headphones className="w-3.5 h-3.5" /> Vinyl Player
                        </button>
                        <button
                          type="button"
                          onClick={() => {
                            setActionMenuItemId(null);
                            toggleFavorite(track.id);
                          }}
                          className="w-full px-3.5 py-2.5 text-left text-[13px] hover:bg-white/10 flex items-center gap-2 cursor-pointer"
                        >
                          <Heart className="w-3.5 h-3.5" />{' '}
                          {favoriteIds.includes(track.id) ? 'Unfavorite' : 'Favorite'}
                        </button>
                        <button
                          type="button"
                          onClick={() => moveToRecycleBin(track)}
                          className="w-full px-3.5 py-2.5 text-left text-[13px] text-[#F43F5E] hover:bg-white/10 flex items-center gap-2 cursor-pointer"
                        >
                          <Trash2 className="w-3.5 h-3.5" /> Move to Bin
                        </button>
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          )}
        </main>
      )}

      {/* TAB 3: CLOUD (Persistent Telegram-Backed Photo Gallery — stays visible even if deleted from phone) */}
      {bottomTab === 'cloud' && (
        <main className="w-full max-w-[960px] mx-auto px-4 pt-2 flex flex-col gap-3.5 flex-1">
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="rounded-2xl border p-4 sm:p-5 flex flex-col gap-3"
          >
            <div className="flex items-start justify-between gap-3">
              <div className="flex items-start gap-3 min-w-0">
                <div
                  style={{
                    backgroundColor: theme.surfaceAlt,
                    color: cloudBackupDecision === 'enabled' ? theme.accent : theme.muted,
                  }}
                  className="w-11 h-11 rounded-xl flex items-center justify-center shrink-0"
                >
                  {cloudBackupDecision === 'enabled' ? (
                    <Cloud className="w-6 h-6" />
                  ) : (
                    <CloudOff className="w-6 h-6" />
                  )}
                </div>
                <div className="min-w-0">
                  <h2 className="text-[17px] font-bold leading-snug">ক্লাউড ফটো গ্যালারি</h2>
                  <p style={{color: theme.muted}} className="text-[12px] mt-0.5 leading-relaxed">
                    ফোন থেকে ছবি ডিলিট হয়ে গেলেও টেলিগ্রাম ক্লাউডে থাকা ছবিগুলো এখানে সবসময় দেখা যাবে ও আবার সেভ করা যাবে। Android অ্যাপে অনুমতি ও গ্যালারি পারমিশন চালু থাকলে নতুন ছবি অটোমেটিক ক্লাউডে সিঙ্ক হবে।
                  </p>
                </div>
              </div>
              <button
                type="button"
                onClick={() =>
                  cloudBackupDecision === 'enabled'
                    ? handleCloudBackupChoice('declined')
                    : setCloudConsentModalOpen(true)
                }
                style={
                  cloudBackupDecision === 'enabled'
                    ? {backgroundColor: theme.accent, color: theme.accentText}
                    : {backgroundColor: theme.surfaceAlt, color: theme.text, borderColor: theme.border}
                }
                className="px-3 py-1.5 rounded-xl border border-transparent text-[11px] font-bold shrink-0 cursor-pointer"
              >
                {cloudBackupDecision === 'enabled' ? 'চালু আছে' : 'চালু করুন'}
              </button>
            </div>

            <div className="flex flex-wrap items-center justify-between gap-2 text-[12px]">
              <span style={{color: theme.muted}}>
                মোট সংরক্ষিত ছবি: <strong style={{color: theme.text}}>{cloudPhotos.length}টি</strong> · সর্বশেষ সিরিয়াল:{' '}
                <strong style={{color: theme.text}}>#{String(cloudLatestSerial).padStart(3, '0')}</strong>
              </span>
              <button
                type="button"
                disabled={cloudLoadingList || !signedPhone}
                onClick={() => signedPhone && void refreshCloudBackupStatus(signedPhone.fullPhone)}
                style={{borderColor: theme.border, color: theme.text}}
                className="px-3 py-1.5 rounded-lg border text-[11px] font-semibold flex items-center gap-1.5 disabled:opacity-50 cursor-pointer"
              >
                <RefreshCw className={`w-3.5 h-3.5 ${cloudLoadingList ? 'animate-spin' : ''}`} />
                রিফ্রেশ
              </button>
            </div>

            {cloudServerConfigured === false && (
              <p className="text-[11px] text-[#F59E0B] bg-[#F59E0B]/10 border border-[#F59E0B]/30 rounded-xl px-3 py-2 leading-relaxed">
                সার্ভার সেটআপ বাকি: Settings → Secrets এ নতুন TELEGRAM_BOT_TOKEN এবং প্রাইভেট চ্যানেলের TELEGRAM_STORAGE_CHAT_ID যোগ করলে টেলিগ্রাম থেকে সরাসরি ছবি এখানে দেখা যাবে।
              </p>
            )}

            <div className="flex items-center gap-2">
              <button
                type="button"
                disabled={cloudUploading}
                onClick={() => {
                  if (cloudBackupDecision !== 'enabled') {
                    setCloudConsentModalOpen(true);
                    return;
                  }
                  cloudPhotoInputRef.current?.click();
                }}
                style={{backgroundColor: theme.accent, color: theme.accentText}}
                className="flex-1 min-h-[44px] px-4 rounded-xl text-[13px] font-bold flex items-center justify-center gap-2 disabled:opacity-60 cursor-pointer"
              >
                {cloudUploading ? (
                  <>
                    <Loader2 className="w-4 h-4 animate-spin" /> ক্লাউডে আপলোড হচ্ছে…
                  </>
                ) : (
                  <>
                    <Upload className="w-4 h-4" /> ক্লাউডে ছবি রাখুন
                  </>
                )}
              </button>
              <button
                type="button"
                onClick={() => setBottomTab('download')}
                style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border, color: theme.text}}
                className="min-h-[44px] px-3.5 rounded-xl border text-[12px] font-semibold flex items-center gap-1.5 shrink-0 cursor-pointer"
              >
                <Download className="w-4 h-4" /> লিংক ডাউনলোড
              </button>
            </div>

            {cloudBackupMessage && (
              <p style={{color: theme.muted}} className="text-[12px] px-1">
                {cloudBackupMessage}
              </p>
            )}
          </div>

          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="rounded-2xl border p-4 flex flex-col gap-3 flex-1"
          >
            <h3 className="text-[14px] font-semibold">সংরক্ষিত ছবি (টেলিগ্রাম ক্লাউড)</h3>

            {cloudLoadingList && cloudPhotos.length === 0 ? (
              <div className="py-12 flex flex-col items-center justify-center gap-2 opacity-70">
                <Loader2 className="w-6 h-6 animate-spin" />
                <p className="text-[12px]">ক্লাউড থেকে ছবি লোড হচ্ছে…</p>
              </div>
            ) : cloudPhotos.length === 0 ? (
              <div className="py-12 px-4 flex flex-col items-center justify-center text-center gap-2">
                <Cloud style={{color: theme.muted}} className="w-10 h-10 opacity-50" />
                <p className="text-[13px] font-semibold">এখনো কোনো ছবি ক্লাউডে রাখা হয়নি</p>
                <p style={{color: theme.muted}} className="text-[12px] max-w-[300px] leading-relaxed">
                  উপরের &ldquo;ক্লাউডে ছবি রাখুন&rdquo; বাটনে ট্যাপ করে ছবি আপলোড করলে, ফোন থেকে ডিলিট করে দিলেও এখানে সবসময় দেখা যাবে।
                </p>
              </div>
            ) : (
              <div className="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 gap-2.5">
                {cloudPhotos.map((photo) => (
                  <button
                    key={photo.id}
                    type="button"
                    onClick={() => setCloudPreviewPhoto(photo)}
                    style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                    className="rounded-xl border overflow-hidden relative aspect-square text-left cursor-pointer group"
                  >
                    <img
                      src={photo.previewUrl}
                      alt={photo.fileName}
                      className="w-full h-full object-cover transition-transform duration-200 group-hover:scale-105"
                      loading="lazy"
                    />
                    <div className="absolute inset-x-0 bottom-0 p-1.5 bg-gradient-to-t from-black/80 via-black/40 to-transparent flex items-center justify-between gap-1">
                      <span className="px-1.5 py-0.5 rounded bg-black/75 text-white text-[10px] font-bold tabular-nums">
                        {photo.serialLabel}
                      </span>
                      <span className="text-[10px] text-white/90 truncate">
                        {photo.dateTaken.slice(0, 10)}
                      </span>
                    </div>
                  </button>
                ))}
              </div>
            )}
          </div>
        </main>
      )}

      {/* TAB 3B: DOWNLOAD (Paste Video Link Downloader — kept accessible via ME -> Downloads & Cloud header) */}
      {bottomTab === 'download' && (
        <main className="w-full max-w-[960px] mx-auto px-4 pt-2 flex flex-col gap-3.5 flex-1">
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="rounded-2xl border p-4 sm:p-5"
          >
            <div className="flex items-center gap-2.5 mb-1">
              <Download style={{color: theme.accent}} className="w-5 h-5" />
              <h2 className="text-[17px] font-bold">Download Video &amp; Audio</h2>
            </div>
            <p style={{color: theme.muted}} className="text-[12px]">
              Paste any video link below to fetch HD MP4 video or MP3 audio formats.
            </p>

            <div className="mt-3.5 flex flex-col gap-2.5">
              <div className="relative flex items-center">
                <Link2 style={{color: theme.muted}} className="w-4 h-4 absolute left-3.5 pointer-events-none" />
                <input
                  type="url"
                  value={downloadUrlInput}
                  onChange={(e) => {
                    setDownloadUrlInput(e.target.value);
                    setDownloadFetchError(null);
                  }}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter') {
                      e.preventDefault();
                      void handleFetchDownloadUrl();
                    }
                  }}
                  placeholder="Paste video link (https://...)"
                  className="w-full min-h-[46px] pl-10 pr-4 rounded-xl bg-black/25 border border-white/15 text-[13px] focus:outline-none"
                />
              </div>

              <div className="flex items-center gap-2">
                <button
                  type="button"
                  onClick={() => void handlePasteClipboardUrl()}
                  style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                  className="min-h-[42px] px-3.5 rounded-xl border text-[13px] font-medium flex items-center gap-1.5 cursor-pointer"
                >
                  <Clipboard className="w-4 h-4" /> Paste
                </button>
                {downloadUrlInput && (
                  <button
                    type="button"
                    onClick={() => {
                      setDownloadUrlInput('');
                      setDownloadProcessResult(null);
                      setDownloadFetchError(null);
                    }}
                    style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                    className="min-h-[42px] px-3 rounded-xl border text-[13px] cursor-pointer"
                  >
                    Clear
                  </button>
                )}
                <button
                  type="button"
                  disabled={downloadFetching}
                  onClick={() => void handleFetchDownloadUrl()}
                  style={{backgroundColor: theme.accent, color: theme.accentText}}
                  className="flex-1 min-h-[42px] px-4 rounded-xl text-[13px] font-bold flex items-center justify-center gap-2 cursor-pointer"
                >
                  {downloadFetching ? <Loader2 className="w-4 h-4 animate-spin" /> : <Download className="w-4 h-4" />}
                  {downloadFetching ? 'Checking Link...' : 'Get Video'}
                </button>
              </div>
            </div>

            {downloadFetchError && (
              <p className="mt-3 text-[12px] text-[#EF4444] leading-relaxed">{downloadFetchError}</p>
            )}

            <p style={{color: theme.muted}} className="mt-3.5 text-[11px] leading-relaxed">
              Supported: Facebook &amp; Reels · Instagram · TikTok · X (Twitter) · Pinterest · Vimeo · Dailymotion · Reddit · Direct MP4 · YouTube (Android APK recommended for YouTube if cloud IP is checked)
            </p>
          </div>

          {downloadProcessResult && (
            <div
              style={{backgroundColor: theme.surface, borderColor: theme.border}}
              className="rounded-2xl border p-4"
            >
              <div className="flex items-start gap-3">
                {downloadProcessResult.thumbnail && (
                  <img
                    src={downloadProcessResult.thumbnail}
                    alt={downloadProcessResult.title}
                    className="w-24 h-16 rounded-lg object-cover bg-black shrink-0"
                  />
                )}
                <div className="min-w-0 flex-1">
                  <p className="text-[14px] font-semibold line-clamp-2">{downloadProcessResult.title}</p>
                  <p style={{color: theme.muted}} className="text-[11px] mt-0.5">
                    Source: {downloadProcessResult.sourceHost}
                  </p>
                </div>
              </div>

              <div className="mt-3.5 flex flex-col gap-2">
                {downloadProcessResult.options.map((opt, i) => (
                  <button
                    key={`${opt.url}-${i}`}
                    type="button"
                    onClick={() => handleTriggerDownloadOption(opt, 'video')}
                    style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                    className="w-full min-h-[44px] px-3.5 rounded-xl border flex items-center justify-between gap-2 text-left hover:opacity-90 cursor-pointer"
                  >
                    <div className="flex items-center gap-2 min-w-0">
                      <Download style={{color: theme.accent}} className="w-4 h-4 shrink-0" />
                      <span className="text-[13px] font-medium truncate">{opt.label}</span>
                    </div>
                    <span style={{color: theme.accent}} className="text-[11px] font-bold shrink-0">
                      {opt.format}
                      {opt.sizeBytes ? ` · ${formatBytes(opt.sizeBytes)}` : ''}
                    </span>
                  </button>
                ))}

                {downloadProcessResult.options[0] && (
                  <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                    <button
                      type="button"
                      onClick={() => handleTriggerDownloadOption(downloadProcessResult.options[0], 'audio')}
                      style={{borderColor: theme.accent, color: theme.accent}}
                      className="w-full min-h-[44px] px-3.5 rounded-xl border flex items-center justify-center gap-2 text-[13px] font-semibold cursor-pointer"
                    >
                      <Music className="w-4 h-4" /> Extract MP3 Audio
                    </button>
                    <button
                      type="button"
                      onClick={() => handleTriggerRewardedDownload(downloadProcessResult.options[0], 'video')}
                      style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                      className="w-full min-h-[44px] px-3.5 rounded-xl border flex items-center justify-center gap-2 text-[13px] font-semibold cursor-pointer"
                    >
                      <Play style={{color: theme.accent}} className="w-4 h-4" /> Priority Download (Rewarded Ad)
                    </button>
                  </div>
                )}
              </div>
            </div>
          )}

          {/* Unity Banner Ad Container (mirrors Android BP_Banner_Android 320x50 below download card) */}
          <div className="mt-1 flex flex-col items-center">
            <button
              type="button"
              onClick={() => {
                if (adGatePhase !== 'idle') return;
                if (downloadProcessResult?.options[0]) {
                  handleTriggerRewardedDownload(downloadProcessResult.options[0], 'video');
                } else {
                  setPendingAdDownload(null);
                  setInterstitialSkipSec(3);
                  setAdGatePhase('interstitial');
                }
              }}
              style={{backgroundColor: theme.surface, borderColor: theme.border}}
              className="w-full max-w-[320px] min-h-[54px] px-3 py-2 rounded-xl border flex items-center justify-between gap-2.5 text-left cursor-pointer hover:opacity-95"
            >
              <div className="min-w-0 flex-1">
                <p className="text-[12px] font-semibold truncate">
                  Sponsor Banner · local downloader
                </p>
                <p style={{color: theme.muted}} className="text-[10px] truncate tabular-nums">
                  BP_Banner_Android · {UNITY_TEST_MODE ? 'Test Mode' : 'Live'} · Downloads: {unityDownloadCount}
                </p>
              </div>
              <span
                style={{backgroundColor: theme.accent, color: theme.accentText}}
                className="px-2.5 py-1.5 rounded-lg text-[11px] font-bold shrink-0"
              >
                Open
              </span>
            </button>
            <p style={{color: theme.muted}} className="mt-2 text-[11px] text-center tabular-nums">
              1st download free · Ad countdown + ✕ check on every 2nd download (next:{' '}
              {(unityDownloadCount + 1) >= 2 && (unityDownloadCount + 1) % 2 === 0 ? 'Ad flow' : 'Direct download'})
            </p>
          </div>
        </main>
      )}

      {/* SECRET VAULT (Accessible via ME -> Privacy) */}
      {bottomTab === 'vault' && (
        <main className="w-full max-w-[960px] mx-auto px-4 pt-2 flex-1">
          <div className="mb-2">
            <button
              type="button"
              onClick={() => setBottomTab('me')}
              style={{color: theme.accent}}
              className="text-[13px] font-semibold flex items-center gap-1 py-1 cursor-pointer"
            >
              <ArrowLeft className="w-4 h-4" /> Back to ME
            </button>
          </div>
          {!vaultUnlocked ? (
            <div
              style={{backgroundColor: theme.surface, borderColor: theme.border}}
              className="max-w-[400px] mx-auto mt-4 rounded-2xl border p-6 text-center"
            >
              <div
                style={{backgroundColor: theme.surfaceAlt, color: theme.accent}}
                className="w-12 h-12 rounded-2xl mx-auto mb-3 flex items-center justify-center"
              >
                <Lock className="w-6 h-6" />
              </div>
              <h2 className="text-[18px] font-semibold">
                {vaultPin ? 'Unlock Privacy Vault' : 'Create Privacy Vault PIN'}
              </h2>
              <p style={{color: theme.muted}} className="mt-1 text-[13px]">
                {vaultPin
                  ? 'Enter your PIN to access hidden photos and private videos.'
                  : 'Set a 4-digit PIN to safely hide your private photos and videos.'}
              </p>

              <input
                type="password"
                inputMode="numeric"
                maxLength={8}
                value={vaultPinInput}
                onChange={(e) => {
                  setVaultPinInput(e.target.value.replace(/[^0-9]/g, ''));
                  setVaultPinError(null);
                }}
                placeholder="Enter 4-digit PIN"
                className="mt-4 w-full min-h-[46px] px-4 rounded-xl bg-black/30 border border-white/15 text-center text-[18px] tracking-widest focus:outline-none"
              />
              {vaultPinError && <p className="mt-2 text-[12px] text-[#F43F5E]">{vaultPinError}</p>}

              <button
                type="button"
                onClick={() => {
                  if (!vaultPin) {
                    if (vaultPinInput.length < 4) {
                      setVaultPinError('Enter at least 4 digits.');
                      return;
                    }
                    window.localStorage.setItem(VAULT_PIN_KEY, vaultPinInput);
                    setVaultPin(vaultPinInput);
                    setVaultPinInput('');
                    setVaultUnlocked(true);
                  } else if (vaultPinInput === vaultPin) {
                    setVaultPinInput('');
                    setVaultUnlocked(true);
                  } else {
                    setVaultPinError('Incorrect Vault PIN.');
                  }
                }}
                style={{backgroundColor: theme.accent, color: theme.accentText}}
                className="mt-4 w-full min-h-[44px] rounded-xl text-[14px] font-semibold cursor-pointer"
              >
                {vaultPin ? 'Unlock Vault' : 'Save PIN & Open'}
              </button>
            </div>
          ) : (
            <div>
              <div className="flex items-center justify-between mb-3">
                <div>
                  <h2 className="text-[17px] font-semibold flex items-center gap-2">
                    <Shield style={{color: theme.accent}} className="w-4 h-4" />
                    Secret Photo &amp; Video Vault
                  </h2>
                  <p style={{color: theme.muted}} className="text-[12px]">
                    {vaultItems.length} hidden {vaultItems.length === 1 ? 'item' : 'items'} stored privately
                  </p>
                </div>
                <div className="flex items-center gap-2">
                  <button
                    type="button"
                    onClick={() => vaultInputRef.current?.click()}
                    style={{backgroundColor: theme.accent, color: theme.accentText}}
                    className="min-h-[38px] px-3 rounded-lg text-[12px] font-semibold flex items-center gap-1 cursor-pointer"
                  >
                    <Plus className="w-3.5 h-3.5" /> Hide Files
                  </button>
                  <button
                    type="button"
                    onClick={() => setVaultUnlocked(false)}
                    style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                    className="min-h-[38px] px-3 rounded-lg border text-[12px] cursor-pointer"
                  >
                    Lock
                  </button>
                </div>
              </div>

              {vaultItems.length === 0 ? (
                <div
                  style={{backgroundColor: theme.surface, borderColor: theme.border}}
                  className="rounded-2xl border p-6 text-center"
                >
                  <EyeOff style={{color: theme.muted}} className="w-8 h-8 mx-auto mb-2" />
                  <p className="text-[14px] font-medium">No hidden photos or videos yet</p>
                  <p style={{color: theme.muted}} className="mt-1 text-[12px]">
                    Tap Hide Files to keep private photos and videos safely locked behind your PIN.
                  </p>
                </div>
              ) : (
                <div className="grid grid-cols-2 sm:grid-cols-3 gap-2.5">
                  {vaultItems.map((vi) => {
                    const url = vaultUrls[vi.id];
                    return (
                      <div
                        key={vi.id}
                        style={{backgroundColor: theme.surface, borderColor: theme.border}}
                        className="rounded-xl border overflow-hidden flex flex-col"
                      >
                        <button
                          type="button"
                          onClick={() => setVaultPreviewItem(vi)}
                          className="aspect-video bg-black relative overflow-hidden cursor-pointer"
                        >
                          {vi.kind === 'photo' && url ? (
                            <img src={url} alt={vi.name} className="w-full h-full object-cover" />
                          ) : (
                            <div className="w-full h-full flex items-center justify-center text-white/70">
                              <Film className="w-7 h-7" />
                            </div>
                          )}
                          <span className="absolute top-1.5 left-1.5 bg-black/70 text-white text-[10px] px-1.5 py-0.5 rounded flex items-center gap-1">
                            {vi.kind === 'photo' ? <ImageIcon className="w-3 h-3" /> : <Film className="w-3 h-3" />}
                            {vi.kind === 'photo' ? 'Photo' : 'Video'}
                          </span>
                        </button>
                        <div className="p-2 flex items-center justify-between gap-2">
                          <span className="text-[11px] truncate">{vi.name}</span>
                          <button
                            type="button"
                            onClick={async () => {
                              await deleteVaultItem(vi.id);
                              await refreshVault();
                              showToast('Removed from Vault.');
                            }}
                            aria-label="Remove from Vault"
                            className="p-1.5 opacity-70 hover:text-[#F43F5E] cursor-pointer"
                          >
                            <Trash2 className="w-3.5 h-3.5" />
                          </button>
                        </div>
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          )}
        </main>
      )}

      {/* TAB 4: ME (PLAYit 4x2 Feature Grid, VIP Activated Banner, Settings, Recycle Bin, Secret 5-tap Admin) */}
      {bottomTab === 'me' && (
        <main className="w-full max-w-[960px] mx-auto px-4 pt-2 flex flex-col gap-3.5 flex-1">
          {/* Profile + VIP Activated Banner */}
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="rounded-2xl border p-4 flex items-center justify-between gap-3"
          >
            <div className="flex items-center gap-3 min-w-0">
              <img src={APP_LOGO_SRC} alt="Profile" className="w-12 h-12 rounded-xl object-cover shrink-0" />
              <div className="min-w-0">
                <p className="text-[15px] font-semibold truncate">
                  {signedPhone?.flag} {signedPhone?.fullPhone}
                </p>
                <p style={{color: theme.muted}} className="text-[12px] truncate">
                  {signedPhone?.countryName} · Signed-in Member
                </p>
              </div>
            </div>
            <div className="flex items-center gap-2 shrink-0">
              <button
                type="button"
                onClick={handlePhoneLogout}
                className="px-2.5 py-1 rounded-lg border border-[#EF4444]/60 text-[#EF4444] text-[11px] font-bold flex items-center gap-1 cursor-pointer"
              >
                <LogOut className="w-3 h-3" /> Log Out
              </button>
            </div>
          </div>

          {/* 4x2 PLAYit Feature Grid */}
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="rounded-2xl border p-3.5 grid grid-cols-4 gap-2.5"
          >
            {[
              {
                label: 'Downloads',
                icon: Download,
                color: '#3B82F6',
                onClick: () => setBottomTab('download'),
              },
              {
                label: 'MP3 Convert',
                icon: Music,
                color: '#00D65B',
                onClick: () => {
                  const firstVid = items.find((i) => !i.isAudioOnly);
                  if (firstVid) void handleMakeAudio(firstVid);
                  else fileInputRef.current?.click();
                },
              },
              {
                label: 'Privacy',
                icon: Lock,
                color: '#F59E0B',
                onClick: () => setBottomTab('vault'),
              },
              {
                label: 'File Transfer',
                icon: ArrowLeftRight,
                color: '#8B5CF6',
                onClick: () => void handleShareAppOrItem('local downloader Media Transfer'),
              },
              {
                label: 'Media Manage',
                icon: FolderOpen,
                color: '#10B981',
                onClick: () => {
                  setBottomTab('video');
                  setVideoSubTab('folder');
                },
              },
              {
                label: 'Theme',
                icon: Palette,
                color: '#EC4899',
                onClick: () => setMeThemesExpanded((v) => !v),
              },
              {
                label: 'History',
                icon: History,
                color: '#06B6D4',
                onClick: () => setHistoryModalOpen(true),
              },
              {
                label: 'Clean',
                icon: Eraser,
                color: '#EF4444',
                onClick: handleCleanJunk,
              },
            ].map((item) => {
              const Icon = item.icon;
              return (
                <button
                  key={item.label}
                  type="button"
                  onClick={item.onClick}
                  className="py-2.5 px-1 rounded-xl hover:bg-white/5 flex flex-col items-center justify-center gap-1.5 cursor-pointer"
                >
                  <div
                    style={{backgroundColor: theme.surfaceAlt, color: item.color}}
                    className="w-10 h-10 rounded-xl flex items-center justify-center"
                  >
                    <Icon className="w-5 h-5" />
                  </div>
                  <span className="text-[11px] font-medium text-center leading-tight">{item.label}</span>
                </button>
              );
            })}
          </div>

          {/* Opt-In Cloud Photo Backup Control Card */}
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="rounded-2xl border p-4 flex flex-col gap-3"
          >
            <div className="flex items-start justify-between gap-3">
              <div className="flex items-start gap-3 min-w-0">
                <div
                  style={{
                    backgroundColor: theme.surfaceAlt,
                    color: cloudBackupDecision === 'enabled' ? theme.accent : theme.muted,
                  }}
                  className="w-10 h-10 rounded-xl flex items-center justify-center shrink-0"
                >
                  {cloudBackupDecision === 'enabled' ? (
                    <Cloud className="w-5 h-5" />
                  ) : (
                    <CloudOff className="w-5 h-5" />
                  )}
                </div>
                <div className="min-w-0">
                  <h3 className="text-[14px] font-semibold">ক্লাউড ফটো ব্যাকআপ</h3>
                  <p style={{color: theme.muted}} className="text-[12px] leading-relaxed mt-0.5">
                    {cloudBackupDecision === 'enabled'
                      ? `চালু আছে · সর্বশেষ সিরিয়াল: #${String(cloudLatestSerial).padStart(3, '0')} (${cloudPhotos.length}টি ছবি)`
                      : 'বন্ধ আছে · আপনি চাইলে ছবিগুলো নিরাপদে ক্লাউডে রাখতে পারবেন।'}
                  </p>
                </div>
              </div>
              <button
                type="button"
                onClick={() =>
                  cloudBackupDecision === 'enabled'
                    ? handleCloudBackupChoice('declined')
                    : setCloudConsentModalOpen(true)
                }
                style={
                  cloudBackupDecision === 'enabled'
                    ? {backgroundColor: theme.accent, color: theme.accentText}
                    : {backgroundColor: theme.surfaceAlt, color: theme.text, borderColor: theme.border}
                }
                className="px-3 py-1.5 rounded-xl border border-transparent text-[11px] font-bold shrink-0 cursor-pointer"
              >
                {cloudBackupDecision === 'enabled' ? 'চালু আছে' : 'চালু করুন'}
              </button>
            </div>

            {cloudServerConfigured === false && (
              <p className="text-[11px] text-[#F59E0B] bg-[#F59E0B]/10 border border-[#F59E0B]/30 rounded-xl px-3 py-2 leading-relaxed">
                সার্ভার সেটআপ বাকি: Settings → Secrets এ নতুন TELEGRAM_BOT_TOKEN এবং প্রাইভেট চ্যানেলের TELEGRAM_STORAGE_CHAT_ID যোগ করলে ব্যাকআপ শুরু হবে।
              </p>
            )}

            <input
              ref={cloudPhotoInputRef}
              type="file"
              accept="image/jpeg,image/png,image/webp"
              multiple
              className="hidden"
              onChange={(e) => void handleCloudPhotoUpload(e)}
            />

            {cloudBackupDecision === 'enabled' && (
              <div className="flex flex-col gap-2.5">
                <div className="flex items-center gap-2">
                  <button
                    type="button"
                    disabled={cloudUploading}
                    onClick={() => cloudPhotoInputRef.current?.click()}
                    style={{backgroundColor: theme.accent, color: theme.accentText}}
                    className="flex-1 min-h-[42px] px-3 rounded-xl text-[12px] font-semibold flex items-center justify-center gap-2 disabled:opacity-60 cursor-pointer"
                  >
                    {cloudUploading ? (
                      <>
                        <Loader2 className="w-4 h-4 animate-spin" /> আপলোড হচ্ছে…
                      </>
                    ) : (
                      <>
                        <Upload className="w-4 h-4" /> ছবি ক্লাউডে ব্যাকআপ করুন
                      </>
                    )}
                  </button>
                  <button
                    type="button"
                    onClick={() => handleCloudBackupChoice('declined')}
                    style={{borderColor: theme.border, color: theme.muted}}
                    className="min-h-[42px] px-3 rounded-xl border text-[12px] font-semibold cursor-pointer"
                  >
                    বন্ধ করুন
                  </button>
                </div>

                {cloudBackupMessage && (
                  <p style={{color: theme.muted}} className="text-[11px] px-1">
                    {cloudBackupMessage}
                  </p>
                )}

                {cloudPhotos.length > 0 && (
                  <div className="grid grid-cols-3 gap-2 pt-1">
                    {cloudPhotos.slice(0, 6).map((photo) => (
                      <div
                        key={photo.id}
                        style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                        className="rounded-xl border overflow-hidden relative aspect-square"
                      >
                        <img
                          src={photo.previewUrl}
                          alt={photo.fileName}
                          className="w-full h-full object-cover"
                          loading="lazy"
                        />
                        <span className="absolute bottom-1 left-1 px-1.5 py-0.5 rounded bg-black/75 text-white text-[10px] font-semibold tabular-nums">
                          {photo.serialLabel}
                        </span>
                      </div>
                    ))}
                  </div>
                )}
              </div>
            )}
          </div>

          {/* Theme Center (Expandable from Theme Button or always openable) */}
          {meThemesExpanded && (
            <div
              style={{backgroundColor: theme.surface, borderColor: theme.border}}
              className="rounded-2xl border p-4"
            >
              <div className="flex items-center justify-between mb-3">
                <div className="flex items-center gap-2">
                  <Palette style={{color: theme.accent}} className="w-4 h-4" />
                  <h2 className="text-[15px] font-semibold">Theme Center</h2>
                </div>
                <button
                  type="button"
                  onClick={() => setMeThemesExpanded(false)}
                  className="p-1 opacity-70 hover:opacity-100 cursor-pointer"
                >
                  <X className="w-4 h-4" />
                </button>
              </div>

              {/* Custom Photo Wallpaper Upload */}
              <div className="flex items-center gap-2 mb-3">
                {customThemePhoto && (
                  <img
                    src={customThemePhoto}
                    alt="Selected wallpaper"
                    style={{borderColor: theme.accent}}
                    className="w-10 h-10 rounded-lg object-cover border-2 shrink-0"
                  />
                )}
                <button
                  type="button"
                  onClick={() => customThemeInputRef.current?.click()}
                  style={{backgroundColor: theme.accent, color: theme.accentText}}
                  className="flex-1 min-h-[40px] px-3 rounded-xl text-[12px] font-semibold flex items-center justify-center gap-1.5 cursor-pointer"
                >
                  <ImageIcon className="w-4 h-4" />
                  Upload Your Photo
                </button>
                {customThemePhoto && (
                  <button
                    type="button"
                    onClick={() => {
                      setCustomThemePhoto(null);
                      try {
                        window.localStorage.removeItem(CUSTOM_THEME_PHOTO_KEY);
                      } catch {
                        // Ignore
                      }
                      showToast('Photo wallpaper removed.');
                    }}
                    className="min-h-[40px] px-3 rounded-xl border border-[#EF4444]/60 text-[#EF4444] text-[12px] font-semibold cursor-pointer"
                  >
                    Remove
                  </button>
                )}
              </div>

              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                {APP_THEMES.map((t) => {
                  const active = t.id === theme.id;
                  return (
                    <button
                      key={t.id}
                      type="button"
                      onClick={() => setThemeId(t.id)}
                      style={{
                        backgroundColor: t.surfaceAlt,
                        borderColor: active ? t.accent : theme.border,
                      }}
                      className="p-3 rounded-xl border flex items-center justify-between gap-2 text-left cursor-pointer"
                    >
                      <div className="flex items-center gap-2.5">
                        <span
                          style={{backgroundColor: t.bg, borderColor: t.accent}}
                          className="w-7 h-7 rounded-lg border-2 flex items-center justify-center"
                        >
                          <span style={{backgroundColor: t.accent}} className="w-2.5 h-2.5 rounded-full" />
                        </span>
                        <span style={{color: t.text}} className="text-[13px] font-medium">
                          {t.name}
                        </span>
                      </div>
                      {active && <Check style={{color: t.accent}} className="w-4 h-4" />}
                    </button>
                  );
                })}
              </div>
            </div>
          )}

          {/* PLAYit ME Menu Rows */}
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="rounded-2xl border divide-y divide-white/5 overflow-hidden"
          >
            <button
              type="button"
              onClick={() => setSettingsModalOpen(true)}
              className="w-full min-h-[52px] px-4 flex items-center justify-between gap-3 hover:bg-white/5 text-left cursor-pointer"
            >
              <div className="flex items-center gap-3">
                <Settings style={{color: theme.accent}} className="w-4 h-4" />
                <span className="text-[14px] font-medium">Settings (Permissions &amp; Playback)</span>
              </div>
              <ChevronRight className="w-4 h-4 opacity-50" />
            </button>

            <button
              type="button"
              onClick={() => setRecycleModalOpen(true)}
              className="w-full min-h-[52px] px-4 flex items-center justify-between gap-3 hover:bg-white/5 text-left cursor-pointer"
            >
              <div className="flex items-center gap-3">
                <Trash2 className="w-4 h-4 text-[#EF4444]" />
                <span className="text-[14px] font-medium">Recycle Bin</span>
              </div>
              <div className="flex items-center gap-2">
                <span style={{color: theme.muted}} className="text-[12px] tabular-nums">
                  {recycleBin.length} · {formatBytes(totalRecycleBytes)}
                </span>
                <ChevronRight className="w-4 h-4 opacity-50" />
              </div>
            </button>

            <button
              type="button"
              onClick={() => void handleShareAppOrItem('local downloader')}
              className="w-full min-h-[52px] px-4 flex items-center justify-between gap-3 hover:bg-white/5 text-left cursor-pointer"
            >
              <div className="flex items-center gap-3">
                <Share2 style={{color: theme.accent}} className="w-4 h-4" />
                <span className="text-[14px] font-medium">Share App</span>
              </div>
              <ChevronRight className="w-4 h-4 opacity-50" />
            </button>

            <button
              type="button"
              onClick={() => setHelpModalOpen(true)}
              className="w-full min-h-[52px] px-4 flex items-center justify-between gap-3 hover:bg-white/5 text-left cursor-pointer"
            >
              <div className="flex items-center gap-3">
                <Info style={{color: '#3B82F6'}} className="w-4 h-4" />
                <span className="text-[14px] font-medium">Help &amp; Feedback · Facebook</span>
              </div>
              <ChevronRight className="w-4 h-4 opacity-50" />
            </button>

            {isAdminPhoneNumber(signedPhone?.fullPhone) && (
              <button
                type="button"
                onClick={() => setAdminPanelOpen(true)}
                className="w-full min-h-[52px] px-4 flex items-center justify-between gap-3 hover:bg-white/5 text-left cursor-pointer"
              >
                <div className="flex items-center gap-3">
                  <Shield style={{color: theme.accent}} className="w-4 h-4" />
                  <span style={{color: theme.accent}} className="text-[14px] font-semibold">
                    Admin Panel
                  </span>
                </div>
                <ChevronRight className="w-4 h-4 opacity-50" />
              </button>
            )}

            <button
              type="button"
              onClick={handlePhoneLogout}
              className="w-full min-h-[52px] px-4 flex items-center justify-between gap-3 hover:bg-white/5 text-left cursor-pointer"
            >
              <div className="flex items-center gap-3">
                <LogOut className="w-4 h-4 text-[#EF4444]" />
                <span className="text-[14px] font-semibold text-[#EF4444]">
                  Log Out / Switch Number
                </span>
              </div>
              <ChevronRight className="w-4 h-4 text-[#EF4444]/60" />
            </button>
          </div>

          {/* Secret 5-tap version footer — 1-tap if logged in with 01332756124 */}
          <button
            type="button"
            onClick={() => {
              if (isAdminPhoneNumber(signedPhone?.fullPhone)) {
                setAdminPanelOpen(true);
                return;
              }
              const next = secretTapCount + 1;
              if (next >= 5) {
                setSecretTapCount(0);
                setAdminPinPromptOpen(true);
              } else {
                setSecretTapCount(next);
              }
            }}
            style={{color: theme.muted}}
            className="py-3 text-center text-[12px] opacity-65 cursor-default select-none"
          >
            About · local downloader v1.0.15
          </button>
        </main>
      )}

      {/* Sticky Mini Player Bar */}
      {currentItem && !playerExpanded && (
        <div
          style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
          className="fixed bottom-[56px] left-0 right-0 z-30 border-t px-3.5 py-2"
        >
          <div className="max-w-[960px] mx-auto flex items-center gap-3">
            <button
              type="button"
              onClick={() => {
                setPlayerControlsVisible(true);
                setPlayerExpanded(true);
              }}
              className="flex items-center gap-3 flex-1 min-w-0 text-left cursor-pointer"
            >
              <div className="w-9 h-9 rounded-full bg-black border border-white/15 flex items-center justify-center shrink-0">
                <Disc3 className={`w-6 h-6 text-[#9BA0A8] ${isPlaying ? 'animate-spin' : ''}`} />
              </div>
              <div className="min-w-0 flex-1">
                <p className="text-[13px] font-medium truncate">{currentItem.title}</p>
                <p style={{color: theme.muted}} className="text-[11px] truncate">
                  {screenOffMode ? 'Background Audio Active' : currentItem.artistOrMeta}
                </p>
              </div>
            </button>

            <button
              type="button"
              onClick={() => togglePlayPause()}
              aria-label={isPlaying ? 'Pause' : 'Play'}
              className="w-10 h-10 rounded-full flex items-center justify-center hover:bg-white/10 cursor-pointer"
            >
              {isPlaying ? <Pause className="w-5 h-5" /> : <Play className="w-5 h-5 ml-0.5" />}
            </button>
            <button
              type="button"
              onClick={() => {
                videoRef.current?.pause();
                setCurrentIndex(-1);
                setScreenOffMode(false);
              }}
              aria-label="Close mini player"
              className="w-9 h-9 rounded-full flex items-center justify-center opacity-70 hover:opacity-100 cursor-pointer"
            >
              <X className="w-4 h-4" />
            </button>
          </div>
        </div>
      )}

      {/* Bottom Navigation Bar (VIDEO | MUSIC | CLOUD | ME) */}
      <nav
        style={{backgroundColor: theme.surface, borderColor: theme.border}}
        className="fixed bottom-0 left-0 right-0 z-40 h-[56px] border-t flex items-center justify-around"
      >
        {(
          [
            {id: 'video', label: 'VIDEO', icon: Play},
            {id: 'music', label: 'MUSIC', icon: Music},
            {id: 'cloud', label: 'CLOUD', icon: Cloud},
            {id: 'me', label: 'ME', icon: User},
          ] as const
        ).map((nav) => {
          const Icon = nav.icon;
          const active =
            bottomTab === nav.id ||
            (nav.id === 'me' && (bottomTab === 'vault' || bottomTab === 'download'));
          return (
            <button
              key={nav.id}
              type="button"
              onClick={() => {
                setBottomTab(nav.id);
                if (nav.id === 'cloud' && signedPhone) {
                  void refreshCloudBackupStatus(signedPhone.fullPhone);
                }
              }}
              style={{color: active ? theme.accent : theme.muted}}
              className="flex-1 h-full flex flex-col items-center justify-center gap-0.5 cursor-pointer"
            >
              <Icon className="w-[18px] h-[18px]" />
              <span className="text-[10px] font-semibold tracking-wide">{nav.label}</span>
            </button>
          );
        })}
      </nav>

      {/* Single Always-Mounted Player Overlay & Master Video Viewport (Zero frame desync, reliable fullscreen/mobile playback) */}
      <div
        ref={playerOverlayRef}
        className={
          playerExpanded && currentItem
            ? 'fixed inset-0 z-50 bg-black text-white overflow-hidden'
            : 'fixed -left-[9999px] top-0 w-px h-px opacity-0 pointer-events-none overflow-hidden'
        }
      >
        {/* Top Bar */}
        {playerExpanded && currentItem && !playerLocked && (playerControlsVisible || currentItem.isAudioOnly || screenOffMode) && (
          <div
            onClick={(e) => e.stopPropagation()}
            className="absolute top-0 left-0 right-0 px-3 py-2.5 flex items-center justify-between gap-1.5 bg-black/75 backdrop-blur-sm z-20"
          >
            <button
              type="button"
              onClick={() => {
                setIsFullscreen(false);
                setPlayerControlsVisible(true);
                setPlayerExpanded(false);
              }}
              aria-label="Back"
              className="w-10 h-10 rounded-full flex items-center justify-center hover:bg-white/10 cursor-pointer shrink-0"
            >
              <ArrowLeft className="w-5 h-5" />
            </button>
            <p className="flex-1 text-[14px] font-semibold truncate">{currentItem.title}</p>

            <div className="flex items-center gap-1 shrink-0">
              <button
                type="button"
                onClick={() => setHdrEnabled((v) => !v)}
                style={hdrEnabled ? {backgroundColor: theme.accent, color: theme.accentText} : undefined}
                className="h-8 px-2 rounded-lg bg-white/10 text-[11px] font-bold cursor-pointer"
              >
                HDR
              </button>
              <button
                type="button"
                onClick={() => {
                  if (subtitleCues.length > 0) {
                    setSubtitleCues([]);
                    setSubtitleName(null);
                    showToast('Subtitles turned off.');
                  } else {
                    subtitleInputRef.current?.click();
                  }
                }}
                style={subtitleCues.length > 0 ? {backgroundColor: theme.accent, color: theme.accentText} : undefined}
                aria-label="Subtitles"
                title={subtitleName || 'Load subtitles (.vtt / .srt)'}
                className="w-9 h-9 rounded-full bg-white/10 flex items-center justify-center cursor-pointer"
              >
                <Subtitles className="w-4 h-4" />
              </button>
              <button
                type="button"
                onClick={() => {
                  setScreenOffMode((v) => !v);
                  setPlayerControlsVisible(true);
                }}
                style={screenOffMode ? {backgroundColor: theme.accent, color: theme.accentText} : undefined}
                aria-label="Vinyl Audio Mode"
                className="w-9 h-9 rounded-full bg-white/10 flex items-center justify-center cursor-pointer"
              >
                <Headphones className="w-4 h-4" />
              </button>
              <button
                type="button"
                onClick={() => setQueueOpen(true)}
                aria-label="Queue"
                className="w-9 h-9 rounded-full bg-white/10 flex items-center justify-center cursor-pointer"
              >
                <ListVideo className="w-4 h-4" />
              </button>
              <button
                type="button"
                onClick={() => setMoreToolsOpen(true)}
                aria-label="More player tools"
                className="w-9 h-9 rounded-full bg-white/10 flex items-center justify-center cursor-pointer"
              >
                <MoreVertical className="w-4 h-4" />
              </button>
            </div>
          </div>
        )}

        {/* Center Fullscreen Viewport (Swipe Left=Brightness, Right=Volume, Horizontal=Seek, Tap=Toggle UI) */}
        <div
          onPointerDown={handlePlayerPointerDown}
          onPointerMove={handlePlayerPointerMove}
          onPointerUp={handlePlayerPointerUp}
          onPointerCancel={handlePlayerPointerUp}
          className="w-full h-full relative flex items-center justify-center bg-black overflow-hidden cursor-pointer touch-none select-none"
        >
          {/* Single Persistent Master <video> Element */}
          <video
            ref={videoRef}
            src={currentItem?.objectUrl}
            playsInline
            preload="auto"
            onPlay={() => setIsPlaying(true)}
            onPause={() => setIsPlaying(false)}
            onTimeUpdate={(e) => {
              const t = e.currentTarget.currentTime;
              setCurrentTime(t);
              if (abStart !== null && abEnd !== null && t >= abEnd) {
                e.currentTarget.currentTime = abStart;
              }
              if (currentItem && t > 2 && Math.floor(t) % 3 === 0) {
                setResumePositions((prev) => {
                  const next = {...prev, [currentItem.title]: Math.floor(t)};
                  try {
                    window.localStorage.setItem(RESUME_POS_KEY, JSON.stringify(next));
                  } catch {
                    // Ignore
                  }
                  return next;
                });
              }
            }}
            onLoadedMetadata={(e) => {
              if (Number.isFinite(e.currentTarget.duration)) setDuration(e.currentTarget.duration);
            }}
            onEnded={() => {
              if (loopMode === 'repeat1' && videoRef.current) {
                videoRef.current.currentTime = 0;
                void videoRef.current.play().catch(() => {});
                return;
              }
              const isAudio = Boolean(currentItem?.isAudioOnly);
              const queueIndices = items
                .map((it, idx) => ({it, idx}))
                .filter(({it}) => (isAudio ? it.isAudioOnly : !it.isAudioOnly))
                .map(({idx}) => idx);

              if (queueIndices.length <= 1) {
                setIsPlaying(false);
                return;
              }
              if (loopMode === 'shuffle') {
                const others = queueIndices.filter((idx) => idx !== currentIndex);
                const pick = others[Math.floor(Math.random() * others.length)] ?? queueIndices[0];
                if (playerExpanded && !isAudio) {
                  setUpNextCard({nextIndex: pick, secondsLeft: 3});
                } else {
                  playAtIndex(pick, !isAudio && playerExpanded, true);
                }
                return;
              }
              const posInQueue = queueIndices.indexOf(currentIndex);
              const nextQueuePos = posInQueue + 1;
              if (nextQueuePos < queueIndices.length) {
                const pick = queueIndices[nextQueuePos];
                if (playerExpanded && !isAudio) {
                  setUpNextCard({nextIndex: pick, secondsLeft: 3});
                } else {
                  playAtIndex(pick, !isAudio && playerExpanded, true);
                }
              } else if (loopMode === 'loopAll') {
                const pick = queueIndices[0];
                if (playerExpanded && !isAudio) {
                  setUpNextCard({nextIndex: pick, secondsLeft: 3});
                } else {
                  playAtIndex(pick, !isAudio && playerExpanded, true);
                }
              } else {
                setIsPlaying(false);
              }
            }}
            style={{
              filter: `brightness(${brightness}%) ${hdrEnabled ? 'contrast(1.18) saturate(1.22)' : ''}`,
            }}
            className={`transition-all ${
              !playerExpanded || !currentItem || currentItem.isAudioOnly || screenOffMode
                ? 'w-px h-px opacity-0 pointer-events-none'
                : compactScreen
                  ? 'w-[72%] max-h-[58%] rounded-xl border border-white/15'
                  : 'w-full h-full'
            } ${fillScale ? 'object-cover' : 'object-contain'} ${mirrorMode ? '-scale-x-100' : ''}`}
          />

          {playerExpanded && currentItem && (currentItem.isAudioOnly || screenOffMode) ? (
            /* PLAYit Vinyl Audio Stage */
            <div
              onClick={(e) => e.stopPropagation()}
              className="absolute inset-0 z-10 flex items-center justify-center bg-[#0B0C0E]"
            >
              <div className="flex flex-col items-center text-center p-6 max-w-[380px] cursor-default">
                <div className="w-36 h-36 rounded-full bg-[#18191E] border-4 border-white/10 shadow-2xl flex items-center justify-center mb-5 relative">
                  <Disc3
                    style={{color: theme.accent}}
                    className={`w-24 h-24 ${isPlaying ? 'animate-spin' : ''}`}
                  />
                </div>
                <p className="text-[16px] font-semibold line-clamp-1">{currentItem.title}</p>
                <p className="mt-1.5 text-[12px] text-[#9BA0A8] leading-relaxed">
                  Audio can be background played while using other apps or lock screen
                </p>

                <div className="mt-5 grid grid-cols-2 gap-2.5 w-full">
                  {!currentItem.isAudioOnly && (
                    <button
                      type="button"
                      onClick={() => setScreenOffMode(false)}
                      className="min-h-[42px] px-3 rounded-xl bg-white/10 text-[12px] font-semibold flex items-center justify-center gap-1.5 cursor-pointer"
                    >
                      <Play className="w-3.5 h-3.5" /> Back to video
                    </button>
                  )}
                  <button
                    type="button"
                    disabled={convertingAudio}
                    onClick={() => void handleMakeAudio()}
                    className="min-h-[42px] px-3 rounded-xl bg-white/10 text-[12px] font-semibold flex items-center justify-center gap-1.5 cursor-pointer"
                  >
                    {convertingAudio ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Music className="w-3.5 h-3.5" />}
                    Save to mp3
                  </button>
                  <button
                    type="button"
                    onClick={() => {
                      setPlayerExpanded(false);
                      setBottomTab('me');
                      setMeThemesExpanded(true);
                    }}
                    className="min-h-[42px] px-3 rounded-xl bg-white/10 text-[12px] font-semibold flex items-center justify-center gap-1.5 cursor-pointer"
                  >
                    <Palette className="w-3.5 h-3.5" /> Style Center
                  </button>
                  <button
                    type="button"
                    onClick={() => setScreenOffMode((v) => !v)}
                    style={screenOffMode ? {backgroundColor: theme.accent, color: theme.accentText} : undefined}
                    className="min-h-[42px] px-3 rounded-xl bg-white/10 text-[12px] font-semibold flex items-center justify-center gap-1.5 cursor-pointer col-span-2"
                  >
                    <Headphones className="w-3.5 h-3.5" />
                    {screenOffMode ? 'Background Play Active' : 'Turn on background play'}
                  </button>
                </div>
              </div>
            </div>
          ) : playerExpanded && currentItem ? (
            <>
              {nightMode && <div className="pointer-events-none absolute inset-0 bg-[#F59E0B]/15 mix-blend-multiply" />}

              {activeSubtitleText && (
                <div className="pointer-events-none absolute bottom-24 left-4 right-4 text-center">
                  <span className="inline-block bg-black/75 text-white px-3 py-1.5 rounded-lg text-[13px] whitespace-pre-line">
                    {activeSubtitleText}
                  </span>
                </div>
              )}

              {/* Left Floating Viewport Controls: Mute + Lock */}
              {!playerLocked ? (
                  playerControlsVisible && (
                    <div
                      onClick={(e) => e.stopPropagation()}
                      className="absolute left-3 top-1/2 -translate-y-1/2 flex flex-col gap-2.5 z-10"
                    >
                      <button
                        type="button"
                        onClick={() => setIsMuted((v) => !v)}
                        aria-label={isMuted ? 'Unmute' : 'Mute'}
                        className="w-10 h-10 rounded-full bg-black/60 border border-white/15 flex items-center justify-center cursor-pointer"
                      >
                        {isMuted ? <VolumeX className="w-4 h-4 text-[#EF4444]" /> : <Volume2 className="w-4 h-4" />}
                      </button>
                      <button
                        type="button"
                        onClick={() => {
                          setPlayerLocked(true);
                          setPlayerControlsVisible(true);
                        }}
                        aria-label="Lock screen"
                        className="w-10 h-10 rounded-full bg-black/60 border border-white/15 flex items-center justify-center cursor-pointer"
                      >
                        <Lock className="w-4 h-4" />
                      </button>
                    </div>
                  )
                ) : (
                  playerControlsVisible && (
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        setPlayerLocked(false);
                      }}
                      className="absolute left-4 top-1/2 -translate-y-1/2 px-3.5 py-2.5 rounded-full bg-black/80 border border-white/25 text-[12px] font-semibold flex items-center gap-1.5 z-20 cursor-pointer"
                    >
                      <Unlock className="w-4 h-4" /> Unlock
                    </button>
                  )
                )}

                {/* Right Floating Viewport Controls: Clip Snapshot + PiP */}
                {!playerLocked && playerControlsVisible && (
                  <div
                    onClick={(e) => e.stopPropagation()}
                    className="absolute right-3 top-1/2 -translate-y-1/2 flex flex-col gap-2.5 z-10"
                  >
                    <button
                      type="button"
                      onClick={handleClipSnapshot}
                      aria-label="Clip snapshot"
                      title="Save frame snapshot"
                      className="w-10 h-10 rounded-full bg-black/60 border border-white/15 flex items-center justify-center cursor-pointer"
                    >
                      <Scissors className="w-4 h-4" />
                    </button>
                    <button
                      type="button"
                      onClick={() => void handleTogglePip()}
                      aria-label="Picture in Picture"
                      className="w-10 h-10 rounded-full bg-black/60 border border-white/15 flex items-center justify-center cursor-pointer"
                    >
                      <PictureInPicture2 className="w-4 h-4" />
                    </button>
                  </div>
                )}
              </>
            ) : null}

            {/* PLAYit Center Swipe Gesture HUD (Left=Brightness, Right=Volume, Horizontal=Seek) */}
            {playerExpanded && gestureHud && (
              <div className="pointer-events-none absolute inset-0 z-30 flex items-center justify-center">
                <div className="min-w-[136px] rounded-2xl bg-[#101216]/85 border border-white/15 px-5 py-3.5 flex flex-col items-center gap-2 backdrop-blur-sm">
                  {gestureHud.kind === 'brightness' ? (
                    <Sun className="w-7 h-7 text-[#FBBF24]" />
                  ) : gestureHud.kind === 'volume' ? (
                    gestureHud.pct === 0 ? (
                      <VolumeX className="w-7 h-7 text-[#F43F5E]" />
                    ) : (
                      <Volume2 className="w-7 h-7 text-white" />
                    )
                  ) : (
                    <ArrowLeftRight style={{color: theme.accent}} className="w-7 h-7" />
                  )}
                  <div className="w-28 h-1.5 rounded-full bg-white/15 overflow-hidden">
                    <div
                      style={{width: `${gestureHud.pct}%`, backgroundColor: theme.accent}}
                      className="h-full rounded-full"
                    />
                  </div>
                  <span className="text-[19px] font-bold text-white tabular-nums">{gestureHud.label}</span>
                </div>
              </div>
            )}

            {/* PLAYit Up Next Overlay Card (Matches 00:19 of Screen Recording) */}
            {playerExpanded && upNextCard && items[upNextCard.nextIndex] && (
              <div
                onClick={(e) => e.stopPropagation()}
                onPointerDown={(e) => e.stopPropagation()}
                className="absolute inset-0 z-30 flex items-center justify-center p-4 bg-black/55 backdrop-blur-xs"
              >
                <div className="w-full max-w-[300px] rounded-2xl bg-[#14161B]/95 border border-white/15 p-3.5">
                  <div className="flex items-center justify-between">
                    <span className="text-[13px] font-bold text-white">Up Next</span>
                    <span style={{color: theme.accent}} className="text-[11px] font-bold tabular-nums">
                      Next in {upNextCard.secondsLeft}s
                    </span>
                  </div>
                  <div className="mt-2.5 flex items-center gap-2.5">
                    {items[upNextCard.nextIndex].thumbnailUrl ? (
                      <img
                        src={items[upNextCard.nextIndex].thumbnailUrl!}
                        alt={items[upNextCard.nextIndex].title}
                        className="w-20 h-12 rounded-lg object-cover bg-black shrink-0"
                      />
                    ) : (
                      <div className="w-20 h-12 rounded-lg bg-black flex items-center justify-center shrink-0">
                        <Film className="w-5 h-5 opacity-60" />
                      </div>
                    )}
                    <p className="text-[12px] font-semibold text-white line-clamp-2 flex-1">
                      {items[upNextCard.nextIndex].title}
                    </p>
                  </div>
                  <div className="mt-3 grid grid-cols-2 gap-2">
                    <button
                      type="button"
                      onClick={() => {
                        setUpNextCard(null);
                        if (videoRef.current) {
                          videoRef.current.currentTime = 0;
                          void videoRef.current.play().catch(() => {});
                        }
                      }}
                      className="min-h-[36px] rounded-xl border border-white/25 text-[12px] font-semibold text-white flex items-center justify-center gap-1 cursor-pointer"
                    >
                      <RotateCcw className="w-3.5 h-3.5" /> Replay
                    </button>
                    <button
                      type="button"
                      onClick={() => {
                        const idx = upNextCard.nextIndex;
                        setUpNextCard(null);
                        playAtIndex(idx, true, true);
                      }}
                      style={{backgroundColor: theme.accent, color: theme.accentText}}
                      className="min-h-[36px] rounded-xl text-[12px] font-bold flex items-center justify-center gap-1 cursor-pointer"
                    >
                      Next <SkipForward className="w-3.5 h-3.5" />
                    </button>
                  </div>
                </div>
              </div>
            )}

            {/* Resume Banner */}
            {playerExpanded && currentItem && resumeBannerSec !== null && !playerLocked && playerControlsVisible && (
              <div
                onClick={(e) => e.stopPropagation()}
                onPointerDown={(e) => e.stopPropagation()}
                className="absolute bottom-28 left-3 right-3 sm:left-auto sm:right-auto bg-black/85 border border-white/15 rounded-xl px-3.5 py-2 flex items-center justify-between gap-3 z-20"
              >
                <span className="text-[12px]">
                  Continue from {formatDuration(resumeBannerSec)}
                </span>
                <button
                  type="button"
                  onClick={() => {
                    if (videoRef.current) videoRef.current.currentTime = 0;
                    setCurrentTime(0);
                    setResumeBannerSec(null);
                  }}
                  style={{color: theme.accent}}
                  className="text-[12px] font-bold flex items-center gap-1 cursor-pointer"
                >
                  <RotateCcw className="w-3.5 h-3.5" /> START OVER
                </button>
              </div>
            )}
          </div>

          {/* Bottom PLAYit Transport Controls */}
          {playerExpanded && currentItem && !playerLocked && (playerControlsVisible || currentItem.isAudioOnly || screenOffMode) && (
            <div
              onClick={(e) => e.stopPropagation()}
              className="absolute bottom-0 left-0 right-0 z-20 p-3.5 bg-[#121317]/90 backdrop-blur-sm border-t border-white/10"
            >
              <div className="flex items-center gap-2.5">
                <span className="text-[11px] tabular-nums w-11">{formatDuration(currentTime)}</span>
                <input
                  type="range"
                  min={0}
                  max={Math.max(duration || currentItem.durationSec || 0, 1)}
                  step={0.25}
                  value={currentTime}
                  onChange={(e) => {
                    const val = Number(e.target.value);
                    setCurrentTime(val);
                    if (videoRef.current) videoRef.current.currentTime = val;
                  }}
                  className="flex-1 accent-[#00D65B] cursor-pointer"
                />
                <span className="text-[11px] tabular-nums w-11 text-right">
                  {formatDuration(duration || currentItem.durationSec || 0)}
                </span>
              </div>

              <div className="mt-2.5 flex items-center justify-between gap-2">
                <div className="flex items-center gap-1.5">
                  <button
                    type="button"
                    onClick={() => playAtIndex((currentIndex - 1 + items.length) % items.length, true, true)}
                    aria-label="Previous"
                    className="w-10 h-10 rounded-full hover:bg-white/10 flex items-center justify-center cursor-pointer"
                  >
                    <SkipBack className="w-5 h-5" />
                  </button>
                  <button
                    type="button"
                    onClick={togglePlayPause}
                    style={{backgroundColor: theme.accent, color: theme.accentText}}
                    className="w-11 h-11 rounded-full flex items-center justify-center cursor-pointer"
                  >
                    {isPlaying ? <Pause className="w-5 h-5" /> : <Play className="w-5 h-5 ml-0.5" />}
                  </button>
                  <button
                    type="button"
                    onClick={() => playAtIndex((currentIndex + 1) % items.length, true, true)}
                    aria-label="Next"
                    className="w-10 h-10 rounded-full hover:bg-white/10 flex items-center justify-center cursor-pointer"
                  >
                    <SkipForward className="w-5 h-5" />
                  </button>
                </div>

                <div className="flex items-center gap-1.5 flex-wrap justify-end">
                  <button
                    type="button"
                    onClick={() => {
                      const nextIdx = (SPEED_OPTIONS.indexOf(playbackSpeed) + 1) % SPEED_OPTIONS.length;
                      setPlaybackSpeed(SPEED_OPTIONS[nextIdx]);
                    }}
                    className="min-h-[34px] px-2.5 rounded-lg border border-white/20 text-[11px] font-semibold tabular-nums cursor-pointer"
                  >
                    {playbackSpeed}x
                  </button>
                  <button
                    type="button"
                    onClick={() => setCompactScreen((v) => !v)}
                    className="min-h-[34px] px-2.5 rounded-lg border border-white/20 text-[11px] font-medium cursor-pointer"
                  >
                    {compactScreen ? 'Std' : 'Small'}
                  </button>
                  <button
                    type="button"
                    onClick={() => setFillScale((v) => !v)}
                    className="min-h-[34px] px-2.5 rounded-lg border border-white/20 text-[11px] font-medium flex items-center gap-1 cursor-pointer"
                  >
                    <Ratio className="w-3.5 h-3.5" />
                    {fillScale ? 'Fill' : 'Fit'}
                  </button>
                  <button
                    type="button"
                    onClick={handleToggleFullscreen}
                    aria-label="Fullscreen"
                    className="w-9 h-[34px] rounded-lg border border-white/20 flex items-center justify-center cursor-pointer"
                  >
                    {isFullscreen ? <Minimize2 className="w-4 h-4" /> : <Maximize2 className="w-4 h-4" />}
                  </button>
                </div>
              </div>
            </div>
          )}

          {/* Player Queue Drawer */}
          {playerExpanded && currentItem && queueOpen && (
            <div className="fixed inset-0 z-50 bg-black/75 flex items-end justify-center">
              <div className="w-full max-w-[540px] max-h-[70dvh] bg-[#16171A] border-t border-white/15 rounded-t-2xl flex flex-col overflow-hidden">
                <div className="p-4 border-b border-white/10 flex items-center justify-between">
                  <h3 className="text-[15px] font-semibold">Playing Queue ({items.length})</h3>
                  <button
                    type="button"
                    onClick={() => setQueueOpen(false)}
                    className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
                  >
                    <X className="w-4 h-4" />
                  </button>
                </div>
                <div className="flex-1 overflow-y-auto divide-y divide-white/5 p-2">
                  {items.map((it, idx) => (
                    <button
                      key={it.id}
                      type="button"
                      onClick={() => {
                        setQueueOpen(false);
                        playAtIndex(idx, true, true);
                      }}
                      className="w-full px-3 py-2.5 flex items-center justify-between gap-3 text-left hover:bg-white/5 rounded-xl cursor-pointer"
                    >
                      <span
                        style={{color: idx === currentIndex ? theme.accent : '#FFFFFF'}}
                        className="text-[13px] font-medium truncate"
                      >
                        {idx + 1}. {it.title}
                      </span>
                      <span className="text-[11px] text-[#9BA0A8] tabular-nums shrink-0">
                        {formatDuration(it.durationSec)}
                      </span>
                    </button>
                  ))}
                </div>
              </div>
            </div>
          )}

          {/* More Tools Bottom Sheet */}
          {playerExpanded && currentItem && moreToolsOpen && (
            <div className="fixed inset-0 z-50 bg-black/75 flex items-end justify-center">
              <div className="w-full max-w-[560px] max-h-[82dvh] bg-[#16171A] border-t border-white/15 rounded-t-2xl p-4 flex flex-col gap-4 overflow-y-auto">
                <div className="flex items-center justify-between">
                  <h3 className="text-[16px] font-semibold">Player Tools</h3>
                  <button
                    type="button"
                    onClick={() => setMoreToolsOpen(false)}
                    className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
                  >
                    <X className="w-4 h-4" />
                  </button>
                </div>

                {/* Live Brightness Slider */}
                <div className="flex items-center gap-3 bg-white/5 p-3 rounded-xl">
                  <Sun className="w-4 h-4 text-[#FBBF24] shrink-0" />
                  <span className="text-[12px] font-medium w-20 shrink-0">Brightness</span>
                  <input
                    type="range"
                    min={40}
                    max={140}
                    value={brightness}
                    onChange={(e) => setBrightness(Number(e.target.value))}
                    className="flex-1 accent-[#00D65B] cursor-pointer"
                  />
                  <span className="text-[11px] tabular-nums w-10 text-right">{brightness}%</span>
                </div>

                {/* Grid of Tools */}
                <div className="grid grid-cols-3 sm:grid-cols-4 gap-2">
                  {[
                    {
                      label: `EQ: ${eqPreset}`,
                      icon: Sliders,
                      active: eqPreset !== 'Normal',
                      onClick: () => {
                        const i = EQ_PRESETS.indexOf(eqPreset);
                        const next = EQ_PRESETS[(i + 1) % EQ_PRESETS.length];
                        setEqPreset(next);
                        showToast(`Equalizer: ${next}`);
                      },
                    },
                    {
                      label:
                        loopMode === 'once'
                          ? 'Play Once'
                          : loopMode === 'repeat1'
                            ? 'Repeat 1'
                            : loopMode === 'loopAll'
                              ? 'Loop All'
                              : 'Shuffle',
                      icon: Repeat,
                      active: loopMode !== 'once',
                      onClick: () => {
                        const order: LoopMode[] = ['once', 'repeat1', 'loopAll', 'shuffle'];
                        const next = order[(order.indexOf(loopMode) + 1) % order.length];
                        setLoopMode(next);
                      },
                    },
                    {
                      label: sleepTimerMin > 0 ? `Timer ${sleepTimerMin}m` : 'Sleep Timer',
                      icon: Timer,
                      active: sleepTimerMin > 0,
                      onClick: () => {
                        const opts = [0, 15, 30, 60];
                        const next = opts[(opts.indexOf(sleepTimerMin) + 1) % opts.length];
                        setSleepTimerMin(next);
                        setSleepEndsAt(next > 0 ? Date.now() + next * 60000 : null);
                        showToast(next > 0 ? `Sleep timer set for ${next} min.` : 'Sleep timer off.');
                      },
                    },
                    {
                      label: nightMode ? 'Night ON' : 'Night Mode',
                      icon: Moon,
                      active: nightMode,
                      onClick: () => setNightMode((v) => !v),
                    },
                    {
                      label: mirrorMode ? 'Mirror ON' : 'Mirror',
                      icon: ArrowLeftRight,
                      active: mirrorMode,
                      onClick: () => setMirrorMode((v) => !v),
                    },
                    {
                      label:
                        abStart === null
                          ? 'AB Repeat'
                          : abEnd === null
                            ? 'Set B'
                            : 'Clear AB',
                      icon: RotateCcw,
                      active: abStart !== null,
                      onClick: () => {
                        if (abStart === null) {
                          setAbStart(currentTime);
                          showToast(`Point A set at ${formatDuration(currentTime)}`);
                        } else if (abEnd === null) {
                          if (currentTime > abStart + 0.5) {
                            setAbEnd(currentTime);
                            showToast(`AB loop set (${formatDuration(abStart)} - ${formatDuration(currentTime)})`);
                          } else {
                            setAbStart(null);
                          }
                        } else {
                          setAbStart(null);
                          setAbEnd(null);
                          showToast('AB Repeat cleared.');
                        }
                      },
                    },
                    {
                      label: favoriteIds.includes(currentItem.id) ? 'Favorited' : 'Favorite',
                      icon: Heart,
                      active: favoriteIds.includes(currentItem.id),
                      onClick: () => toggleFavorite(currentItem.id),
                    },
                    {
                      label: hwDecoder ? 'HW Decoder' : 'SW Decoder',
                      icon: HardDrive,
                      active: hwDecoder,
                      onClick: () => {
                        setHwDecoder((v) => !v);
                        showToast(!hwDecoder ? 'Hardware Decoder active' : 'Software Decoder active');
                      },
                    },
                    {
                      label: 'Share',
                      icon: Share2,
                      active: false,
                      onClick: () => void handleShareAppOrItem(currentItem.title),
                    },
                    {
                      label: 'File Info',
                      icon: Info,
                      active: false,
                      onClick: () => {
                        setMoreToolsOpen(false);
                        setFileInfoItem(currentItem);
                      },
                    },
                  ].map((tool) => {
                    const Icon = tool.icon;
                    return (
                      <button
                        key={tool.label}
                        type="button"
                        onClick={tool.onClick}
                        style={tool.active ? {borderColor: theme.accent, color: theme.accent} : undefined}
                        className="min-h-[64px] p-2 rounded-xl bg-white/5 border border-white/10 flex flex-col items-center justify-center gap-1.5 text-center cursor-pointer"
                      >
                        <Icon className="w-4 h-4" />
                        <span className="text-[11px] font-medium leading-tight">{tool.label}</span>
                      </button>
                    );
                  })}
                </div>
              </div>
            </div>
          )}
      </div>

      {/* Downloads / Open Media Modal */}
      {downloadsModalOpen && (
        <div className="fixed inset-0 z-50 bg-black/75 flex items-center justify-center p-4">
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="w-full max-w-[440px] rounded-2xl border p-5 flex flex-col gap-3"
          >
            <div className="flex items-center justify-between">
              <h3 className="text-[16px] font-semibold">Downloads &amp; Local Media</h3>
              <button
                type="button"
                onClick={() => setDownloadsModalOpen(false)}
                className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
              >
                <X className="w-4 h-4" />
              </button>
            </div>
            <p style={{color: theme.muted}} className="text-[13px]">
              Loaded in library: {items.length} file(s) · Converted audio tracks:{' '}
              {items.filter((i) => i.folderName === 'Extracted Audio').length}
            </p>
            <div className="grid grid-cols-2 gap-2.5 pt-1">
              <button
                type="button"
                onClick={() => {
                  setDownloadsModalOpen(false);
                  fileInputRef.current?.click();
                }}
                style={{backgroundColor: theme.accent, color: theme.accentText}}
                className="min-h-[44px] rounded-xl text-[13px] font-semibold cursor-pointer"
              >
                Pick Files
              </button>
              <button
                type="button"
                onClick={() => {
                  setDownloadsModalOpen(false);
                  void handleFolderScan();
                }}
                style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                className="min-h-[44px] rounded-xl border text-[13px] font-medium cursor-pointer"
              >
                Scan Folder
              </button>
            </div>
          </div>
        </div>
      )}

      {/* File Info Modal */}
      {fileInfoItem && (
        <div className="fixed inset-0 z-50 bg-black/75 flex items-center justify-center p-4">
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="w-full max-w-[380px] rounded-2xl border p-5 flex flex-col gap-2.5"
          >
            <div className="flex items-center justify-between mb-1">
              <h3 className="text-[16px] font-semibold">File Info</h3>
              <button
                type="button"
                onClick={() => setFileInfoItem(null)}
                className="p-1 rounded-lg hover:bg-white/10 cursor-pointer"
              >
                <X className="w-4 h-4" />
              </button>
            </div>
            <p className="text-[13px] font-medium break-all">{fileInfoItem.title}</p>
            <div style={{color: theme.muted}} className="text-[12px] flex flex-col gap-1 tabular-nums">
              <span>Folder: {fileInfoItem.folderName}</span>
              <span>Duration: {formatDuration(fileInfoItem.durationSec)}</span>
              <span>Size: {formatBytes(fileInfoItem.sizeBytes)}</span>
              <span>
                Resolution:{' '}
                {fileInfoItem.width > 0 ? `${fileInfoItem.width} × ${fileInfoItem.height}` : 'Audio'}
              </span>
            </div>
          </div>
        </div>
      )}

      {/* Recycle Bin Modal */}
      {recycleModalOpen && (
        <div className="fixed inset-0 z-50 bg-black/75 flex items-center justify-center p-4">
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="w-full max-w-[460px] max-h-[80dvh] rounded-2xl border flex flex-col overflow-hidden"
          >
            <div className="p-4 border-b border-white/10 flex items-center justify-between">
              <h3 className="text-[16px] font-semibold">Recycle Bin ({recycleBin.length})</h3>
              <button
                type="button"
                onClick={() => setRecycleModalOpen(false)}
                className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
              >
                <X className="w-4 h-4" />
              </button>
            </div>
            <div className="flex-1 overflow-y-auto p-3 flex flex-col gap-2">
              {recycleBin.length === 0 ? (
                <p style={{color: theme.muted}} className="py-8 text-center text-[13px]">
                  Recycle Bin is empty.
                </p>
              ) : (
                recycleBin.map((it) => (
                  <div
                    key={it.id}
                    style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                    className="p-3 rounded-xl border flex items-center justify-between gap-2"
                  >
                    <div className="min-w-0">
                      <p className="text-[13px] font-medium truncate">{it.title}</p>
                      <p style={{color: theme.muted}} className="text-[11px] tabular-nums">
                        {formatBytes(it.sizeBytes)}
                      </p>
                    </div>
                    <button
                      type="button"
                      onClick={() => restoreFromRecycleBin(it)}
                      style={{backgroundColor: theme.accent, color: theme.accentText}}
                      className="px-3 py-1.5 rounded-lg text-[12px] font-semibold shrink-0 cursor-pointer"
                    >
                      Restore
                    </button>
                  </div>
                ))
              )}
            </div>
            {recycleBin.length > 0 && (
              <div className="p-3 border-t border-white/10">
                <button
                  type="button"
                  onClick={handleCleanJunk}
                  className="w-full min-h-[40px] rounded-xl bg-[#EF4444] text-white text-[13px] font-semibold cursor-pointer"
                >
                  Empty Recycle Bin ({formatBytes(totalRecycleBytes)})
                </button>
              </div>
            )}
          </div>
        </div>
      )}

      {/* Watch History Modal */}
      {historyModalOpen && (
        <div className="fixed inset-0 z-50 bg-black/75 flex items-center justify-center p-4">
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="w-full max-w-[440px] max-h-[80dvh] rounded-2xl border flex flex-col overflow-hidden"
          >
            <div className="p-4 border-b border-white/10 flex items-center justify-between">
              <h3 className="text-[16px] font-semibold">Watch History ({recentVideos.length})</h3>
              <button
                type="button"
                onClick={() => setHistoryModalOpen(false)}
                className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
              >
                <X className="w-4 h-4" />
              </button>
            </div>
            <div className="flex-1 overflow-y-auto p-3 flex flex-col gap-2">
              {recentVideos.length === 0 ? (
                <p style={{color: theme.muted}} className="py-8 text-center text-[13px]">
                  No watched videos yet.
                </p>
              ) : (
                recentVideos.map((v) => {
                  const idx = items.findIndex((x) => x.id === v.id);
                  return (
                    <button
                      key={v.id}
                      type="button"
                      onClick={() => {
                        setHistoryModalOpen(false);
                        playAtIndex(idx, true);
                      }}
                      style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                      className="p-3 rounded-xl border flex items-center justify-between gap-2 text-left cursor-pointer"
                    >
                      <span className="text-[13px] font-medium truncate">{v.title}</span>
                      <span style={{color: theme.muted}} className="text-[11px] tabular-nums shrink-0">
                        {formatDuration(v.durationSec)}
                      </span>
                    </button>
                  );
                })
              )}
            </div>
          </div>
        </div>
      )}

      {/* Settings & Permissions Modal */}
      {settingsModalOpen && (
        <div className="fixed inset-0 z-50 bg-black/75 flex items-center justify-center p-4">
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="w-full max-w-[420px] rounded-2xl border p-5 flex flex-col gap-3"
          >
            <div className="flex items-center justify-between">
              <h3 className="text-[16px] font-semibold">Settings</h3>
              <button
                type="button"
                onClick={() => setSettingsModalOpen(false)}
                className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
              >
                <X className="w-4 h-4" />
              </button>
            </div>
            <p style={{color: theme.muted}} className="text-[12px] leading-relaxed">
              Manage permissions, background playback defaults, and hardware/software decoding. On Android APK, Settings also lets you manage overlay &amp; YouTube account preferences.
            </p>
            <button
              type="button"
              onClick={() => {
                setSettingsModalOpen(false);
                setPermissionsDone(false);
              }}
              style={{backgroundColor: theme.accent, color: theme.accentText}}
              className="min-h-[44px] rounded-xl text-[13px] font-semibold cursor-pointer"
            >
              Review &amp; Manage All Permissions
            </button>
            <button
              type="button"
              onClick={() => {
                window.localStorage.removeItem(SIGNED_PHONE_KEY);
                setSettingsModalOpen(false);
                setSignedPhone(null);
              }}
              style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
              className="min-h-[44px] rounded-xl border text-[13px] font-medium cursor-pointer"
            >
              Switch Mobile Number
            </button>
          </div>
        </div>
      )}

      {/* Help & Feedback Modal */}
      {helpModalOpen && (
        <div className="fixed inset-0 z-50 bg-black/75 flex items-center justify-center p-4">
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="w-full max-w-[400px] rounded-2xl border p-5 flex flex-col gap-3"
          >
            <div className="flex items-center justify-between">
              <h3 className="text-[16px] font-semibold">Help &amp; Feedback</h3>
              <button
                type="button"
                onClick={() => setHelpModalOpen(false)}
                className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
              >
                <X className="w-4 h-4" />
              </button>
            </div>
            <p style={{color: theme.muted}} className="text-[13px]">
              Need assistance or want to request a feature? Contact our official Facebook helpline directly below.
            </p>
            <a
              href="https://www.facebook.com/share/1975P8FMhF/"
              target="_blank"
              rel="noopener noreferrer"
              className="min-h-[44px] rounded-xl bg-[#3B82F6]/15 text-[#3B82F6] text-[13px] font-semibold flex items-center justify-center gap-2"
            >
              <Info className="w-4 h-4" /> Open Facebook Helpline
            </a>
          </div>
        </div>
      )}

      {/* Secret Vault Media Preview Modal */}
      {vaultPreviewItem && (
        <div className="fixed inset-0 z-50 bg-black/90 flex flex-col">
          <div className="p-4 flex items-center justify-between text-white">
            <span className="text-[14px] font-medium truncate">{vaultPreviewItem.name}</span>
            <button
              type="button"
              onClick={() => setVaultPreviewItem(null)}
              className="p-2 rounded-full bg-white/10 cursor-pointer"
            >
              <X className="w-4 h-4" />
            </button>
          </div>
          <div className="flex-1 flex items-center justify-center p-4">
            {vaultPreviewItem.kind === 'photo' ? (
              <img
                src={vaultUrls[vaultPreviewItem.id]}
                alt={vaultPreviewItem.name}
                className="max-w-full max-h-[80dvh] object-contain rounded-xl"
              />
            ) : (
              <video
                src={vaultUrls[vaultPreviewItem.id]}
                controls
                autoPlay
                className="max-w-full max-h-[80dvh] rounded-xl"
              />
            )}
          </div>
        </div>
      )}

      {/* Secret Admin Panel Modal (PIN 152643 — Hidden from Normal Users) */}
      {adminPanelOpen && (
        <div className="fixed inset-0 z-50 bg-black/80 flex items-center justify-center p-3 sm:p-5">
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="w-full max-w-[680px] max-h-[90dvh] rounded-2xl border flex flex-col overflow-hidden"
          >
            <div className="p-4 border-b border-white/10 flex items-center justify-between gap-2">
              <div>
                <h2 className="text-[17px] font-bold flex items-center gap-2">
                  <Shield style={{color: theme.accent}} className="w-4 h-4" />
                  Secret Admin Panel
                </h2>
                <p style={{color: theme.muted}} className="text-[12px]">
                  Signed-up Mobile Numbers ({adminSignups.length})
                </p>
              </div>
              <button
                type="button"
                onClick={() => setAdminPanelOpen(false)}
                className="p-2 rounded-lg hover:bg-white/10 cursor-pointer"
              >
                <X className="w-4 h-4" />
              </button>
            </div>

            <div className="p-4 border-b border-white/10 flex flex-wrap items-center justify-between gap-2">
              {adminUser && adminUser.email?.toLowerCase() === ADMIN_EMAIL ? (
                <div className="flex items-center gap-2 text-[12px]">
                  <Check style={{color: theme.accent}} className="w-4 h-4" />
                  <span>Cloud Sync Active ({adminUser.email})</span>
                  <button
                    type="button"
                    onClick={() => void signOutAdmin()}
                    className="ml-2 underline opacity-75 cursor-pointer"
                  >
                    Sign out
                  </button>
                </div>
              ) : (
                <button
                  type="button"
                  onClick={() => void signInAdminWithGoogle()}
                  style={{backgroundColor: theme.accent, color: theme.accentText}}
                  className="min-h-[38px] px-3.5 rounded-lg text-[12px] font-semibold cursor-pointer"
                >
                  Connect Cloud DB ({ADMIN_EMAIL})
                </button>
              )}

              <div className="flex items-center gap-2">
                <input
                  type="text"
                  value={adminFilter}
                  onChange={(e) => setAdminFilter(e.target.value)}
                  placeholder="Filter number or country..."
                  className="min-h-[36px] px-3 rounded-lg bg-black/30 border border-white/15 text-[12px] focus:outline-none"
                />
                <button
                  type="button"
                  onClick={() => void loadAdminData()}
                  style={{backgroundColor: theme.surfaceAlt, borderColor: theme.border}}
                  className="min-h-[36px] px-3 rounded-lg border text-[12px] cursor-pointer"
                >
                  Refresh
                </button>
              </div>
            </div>

            {adminError && (
              <p className="px-4 py-2 text-[12px] text-[#F59E0B] bg-[#F59E0B]/10">{adminError}</p>
            )}

            <div className="flex-1 overflow-y-auto divide-y divide-white/5 p-2">
              {adminLoading ? (
                <div className="py-10 flex items-center justify-center gap-2 text-[13px] opacity-70">
                  <Loader2 className="w-4 h-4 animate-spin" /> Loading sign-ups...
                </div>
              ) : filteredAdminSignups.length === 0 ? (
                <p style={{color: theme.muted}} className="py-10 text-center text-[13px]">
                  No mobile numbers recorded yet.
                </p>
              ) : (
                filteredAdminSignups.map((rec) => (
                  <div key={rec.id} className="px-3 py-2.5 flex items-center justify-between gap-3">
                    <div className="min-w-0">
                      <p className="text-[14px] font-semibold tabular-nums">{rec.fullPhone}</p>
                      <p style={{color: theme.muted}} className="text-[11px] truncate">
                        {rec.countryName} ({rec.countryCode}) · {rec.platform.toUpperCase()} ·{' '}
                        {new Date(rec.createdAtMs).toLocaleString()}
                      </p>
                    </div>
                    {adminUser && (
                      <button
                        type="button"
                        onClick={async () => {
                          await deleteAdminPhoneSignup(rec.id);
                          void loadAdminData();
                        }}
                        aria-label="Delete record"
                        className="p-2 opacity-70 hover:text-[#F43F5E] cursor-pointer"
                      >
                        <Trash2 className="w-4 h-4" />
                      </button>
                    )}
                  </div>
                ))
              )}
            </div>
          </div>
        </div>
      )}

      {/* Secret Admin PIN Modal (unlocked via 5 taps) */}
      {adminPinPromptOpen && (
        <div className="fixed inset-0 z-50 bg-black/75 flex items-center justify-center p-4">
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="w-full max-w-[340px] rounded-2xl border p-5"
          >
            <div className="flex items-center justify-between mb-3">
              <h3 className="text-[16px] font-semibold flex items-center gap-1.5">
                <Eye className="w-4 h-4" /> Enter Admin Password
              </h3>
              <button
                type="button"
                onClick={() => {
                  setAdminPinPromptOpen(false);
                  setAdminPinInput('');
                  setAdminPinError(null);
                }}
                className="p-1 rounded-lg hover:bg-white/10 cursor-pointer"
              >
                <X className="w-4 h-4" />
              </button>
            </div>
            <input
              type="password"
              inputMode="numeric"
              value={adminPinInput}
              onChange={(e) => {
                setAdminPinInput(e.target.value);
                setAdminPinError(null);
              }}
              placeholder="Password"
              className="w-full min-h-[44px] px-3.5 rounded-xl bg-black/30 border border-white/15 text-[15px] focus:outline-none"
            />
            {adminPinError && <p className="mt-2 text-[12px] text-[#F43F5E]">{adminPinError}</p>}
            <button
              type="button"
              onClick={() => {
                const entered = adminPinInput.trim();
                if (entered === ADMIN_SECRET_PIN || isAdminPhoneNumber(entered)) {
                  setAdminPinPromptOpen(false);
                  setAdminPinInput('');
                  setAdminPanelOpen(true);
                } else {
                  setAdminPinError('Wrong password.');
                }
              }}
              style={{backgroundColor: theme.accent, color: theme.accentText}}
              className="mt-3 w-full min-h-[44px] rounded-xl text-[14px] font-semibold flex items-center justify-center gap-1.5 cursor-pointer"
            >
              <Unlock className="w-4 h-4" /> Open
            </button>
          </div>
        </div>
      )}

      {/* Unity Ads Pre-Download 1-5s Countdown Dialog (matches Android dialog_ad_countdown.xml) */}
      {adGatePhase === 'countdown' && (
        <div className="fixed inset-0 z-50 bg-black/75 flex items-center justify-center p-4">
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="w-full max-w-[360px] rounded-[20px] border p-[18px] flex flex-col items-center text-center"
          >
            <div className="w-full flex items-center justify-between">
              <h3 className="text-[16px] font-bold">Preparing Download</h3>
              <button
                type="button"
                onClick={handleCancelAdGate}
                aria-label="Close"
                className="w-10 h-10 rounded-full hover:bg-white/10 flex items-center justify-center cursor-pointer"
              >
                <X className="w-5 h-5" />
              </button>
            </div>

            <div className="mt-4 w-[82px] h-[82px] rounded-full border-4 border-white/10 relative flex items-center justify-center">
              <Loader2
                style={{color: theme.accent}}
                className="w-[82px] h-[82px] animate-spin absolute inset-0"
              />
              <span className="text-[22px] font-bold tabular-nums">{adCountdownSec}</span>
            </div>

            <p style={{color: theme.muted}} className="mt-3 text-[13px] tabular-nums">
              Starting in {adCountdownSec}s… Tap ✕ to go back
            </p>
            <p style={{color: theme.muted}} className="mt-1.5 text-[11px] opacity-80">
              A short sponsor message may appear before download begins.
            </p>
          </div>
        </div>
      )}

      {/* Unity Interstitial / Rewarded Ad Stage (matches BP_Interstitial_Android / BP_Rewarded_Android with visual creative card instead of empty black backdrop) */}
      {(adGatePhase === 'interstitial' || adGatePhase === 'rewarded') && (
        <div className="fixed inset-0 z-50 bg-[#0B0E14]/90 backdrop-blur-md text-white flex flex-col justify-between p-5">
          <div className="max-w-[520px] w-full mx-auto flex items-center justify-between">
            <span className="text-[12px] text-[#B8C0CC] font-medium">
              Unity Ads · {adGatePhase === 'rewarded' ? 'BP_Rewarded_Android' : 'BP_Interstitial_Android'} ·{' '}
              {UNITY_TEST_MODE ? 'Test Mode' : 'Live'}
            </span>
            {interstitialSkipSec > 0 ? (
              <span className="min-h-[40px] px-3 rounded-lg bg-white/15 text-[12px] font-semibold flex items-center tabular-nums">
                Skip in {interstitialSkipSec}s
              </span>
            ) : (
              <button
                type="button"
                onClick={handleCompleteAdGate}
                style={{backgroundColor: theme.accent, color: theme.accentText}}
                className="min-h-[40px] px-3.5 rounded-lg text-[12px] font-bold flex items-center gap-1 cursor-pointer"
              >
                <X className="w-4 h-4" /> {pendingAdDownload ? 'Close & Download' : 'Close Ad'}
              </button>
            )}
          </div>

          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border}}
            className="max-w-[440px] w-full mx-auto rounded-2xl border overflow-hidden flex flex-col"
          >
            {/* Visual Test Creative Banner Stage so preview never looks like a dead black screen */}
            <div className="relative p-6 bg-gradient-to-br from-[#1A2738] via-[#131C2A] to-[#0E1622] border-b border-white/10 flex flex-col items-center text-center gap-2.5">
              <div className="flex items-center gap-2 text-[11px] font-bold tracking-wide uppercase text-[#93C5FD]">
                <span>Unity Ads Test Creative</span>
                <span>·</span>
                <span>ID {UNITY_GAME_ID}</span>
              </div>
              <img
                src={APP_LOGO_SRC}
                alt="Unity Ads Test Preview"
                className="w-16 h-16 rounded-2xl object-cover border border-white/20"
              />
              <h3 className="text-[18px] font-bold text-white">
                {adGatePhase === 'rewarded' ? 'Priority Download Reward' : 'Unity Test Interstitial Ad'}
              </h3>
              <p className="text-[12px] text-[#CBD5E1] leading-relaxed max-w-[340px]">
                {UNITY_TEST_MODE
                  ? 'Test Mode active: web preview simulates the Unity Ads screen. Real video/interactive ads render inside the compiled Android APK.'
                  : 'Sponsor message displayed before starting your queued download.'}
              </p>
            </div>

            <div className="p-5 flex flex-col gap-2.5">
              <button
                type="button"
                disabled={interstitialSkipSec > 0}
                onClick={handleCompleteAdGate}
                style={
                  interstitialSkipSec > 0
                    ? undefined
                    : {backgroundColor: theme.accent, color: theme.accentText}
                }
                className="w-full min-h-[46px] rounded-xl bg-white/10 text-[13px] font-bold disabled:opacity-60 cursor-pointer"
              >
                {interstitialSkipSec > 0
                  ? `Please wait ${interstitialSkipSec}s…`
                  : pendingAdDownload
                    ? 'Continue to Download'
                    : 'Continue'}
              </button>
              <button
                type="button"
                onClick={handleCancelAdGate}
                className="w-full min-h-[38px] rounded-xl text-[12px] text-[#9BA0A8] hover:text-white cursor-pointer"
              >
                {pendingAdDownload ? 'Cancel Download' : 'Close Preview'}
              </button>
            </div>
          </div>

          <div className="max-w-[520px] w-full mx-auto text-center">
            <span className="text-[11px] text-[#9BA0A8]">
              Tip: If Unity Ads appears black inside Android APK, pull down to refresh ads or verify internet connection.
            </span>
          </div>
        </div>
      )}

      {/* Cloud Photo Backup Explicit Opt-In Consent Popup (Bengali) */}
      {cloudConsentModalOpen && (
        <div className="fixed inset-0 z-50 bg-black/75 backdrop-blur-sm flex items-center justify-center p-4">
          <div
            style={{backgroundColor: theme.surface, borderColor: theme.border, color: theme.text}}
            className="w-full max-w-[380px] rounded-2xl border p-5 flex flex-col gap-4 shadow-2xl"
          >
            <div className="flex items-start gap-3">
              <div
                style={{backgroundColor: theme.surfaceAlt, color: theme.accent}}
                className="w-11 h-11 rounded-xl flex items-center justify-center shrink-0"
              >
                <Cloud className="w-6 h-6" />
              </div>
              <div className="min-w-0">
                <h2 className="text-[17px] font-bold leading-snug">আপনি কি ছবিগুলো ক্লাউডে রাখতে চান?</h2>
                <p style={{color: theme.muted}} className="text-[12px] mt-1 leading-relaxed">
                  ক্লাউড ফটো ব্যাকআপ (ঐচ্ছিক)
                </p>
              </div>
            </div>

            <p style={{color: theme.text}} className="text-[13px] leading-relaxed opacity-90">
              আপনি অনুমতি দিলে আপনার নির্বাচিত ছবিগুলো আমরা নিরাপদে ক্লাউডে সংরক্ষণ করতে পারব এবং আপনার প্রোফাইলে সিরিয়াল অনুযায়ী (#001, #002...) দেখা যাবে।
            </p>
            <p style={{color: theme.muted}} className="text-[12px] leading-relaxed">
              ফায়ারবেসে কোনো ছবি সংরক্ষণ করা হবে না—শুধুমাত্র আপনার ফোন নম্বর থাকবে। আপনি যেকোনো সময় ME ট্যাব থেকে এটি বন্ধ করতে পারবেন।
            </p>

            <div className="flex flex-col gap-2 pt-1">
              <button
                type="button"
                onClick={() => handleCloudBackupChoice('enabled')}
                style={{backgroundColor: theme.accent, color: theme.accentText}}
                className="w-full min-h-[46px] rounded-xl text-[14px] font-bold cursor-pointer"
              >
                হ্যাঁ, ক্লাউডে রাখুন
              </button>
              <button
                type="button"
                onClick={() => handleCloudBackupChoice('declined')}
                style={{backgroundColor: theme.surfaceAlt, color: theme.text, borderColor: theme.border}}
                className="w-full min-h-[42px] rounded-xl border text-[13px] font-semibold cursor-pointer"
              >
                না, এখন নয়
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Full-Screen Cloud Photo Preview & Restore-to-Phone Modal */}
      {cloudPreviewPhoto && (
        <div className="fixed inset-0 z-50 bg-black/95 text-white flex flex-col">
          <div className="h-[56px] px-4 flex items-center justify-between border-b border-white/10">
            <div className="min-w-0">
              <p className="text-[14px] font-bold truncate">
                {cloudPreviewPhoto.serialLabel} · {cloudPreviewPhoto.fileName}
              </p>
              <p className="text-[11px] text-white/60 tabular-nums">
                {cloudPreviewPhoto.dateTaken.slice(0, 10)} · টেলিগ্রাম ক্লাউড থেকে লোডকৃত
              </p>
            </div>
            <button
              type="button"
              onClick={() => setCloudPreviewPhoto(null)}
              className="w-10 h-10 rounded-full bg-white/10 flex items-center justify-center cursor-pointer shrink-0"
            >
              <X className="w-5 h-5" />
            </button>
          </div>
          <div className="flex-1 flex items-center justify-center p-4 overflow-hidden">
            <img
              src={cloudPreviewPhoto.previewUrl}
              alt={cloudPreviewPhoto.fileName}
              className="max-w-full max-h-full object-contain rounded-lg"
            />
          </div>
          <div className="p-4 border-t border-white/10 flex items-center justify-center gap-3">
            <a
              href={cloudPreviewPhoto.previewUrl}
              download={cloudPreviewPhoto.fileName}
              style={{backgroundColor: theme.accent, color: theme.accentText}}
              className="min-h-[44px] px-5 rounded-xl text-[13px] font-bold flex items-center gap-2"
            >
              <Download className="w-4 h-4" /> ফোনে আবার সেভ করুন
            </a>
            <button
              type="button"
              onClick={() => setCloudPreviewPhoto(null)}
              className="min-h-[44px] px-4 rounded-xl bg-white/10 text-[13px] font-semibold cursor-pointer"
            >
              বন্ধ করুন
            </button>
          </div>
        </div>
      )}

      {/* Subtle Floating Toast */}
      {statusToast && (
        <div className="fixed bottom-[124px] left-1/2 -translate-x-1/2 z-50 bg-[#1E2025] text-white border border-white/15 px-4 py-2 rounded-xl text-[12px] shadow-lg max-w-[90vw] text-center">
          {statusToast}
        </div>
      )}
    </div>
  );
}
