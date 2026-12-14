import {initializeApp, getApps, getApp} from 'firebase/app';
import {
  fetchAndActivate,
  getBoolean,
  getRemoteConfig,
  getString,
  type RemoteConfig,
} from 'firebase/remote-config';
import firebaseConfig from '../firebase-applet-config.json';

export interface AppRemoteSettings {
  defaultVideoQuality: number;
  enableAudioTab: boolean;
  showCommunitySection: boolean;
  autoFetchOnShare: boolean;
  maintenanceMode: boolean;
  appNoticeMessage: string;
  facebookUrl: string;
  telegramUrl: string;
}

export const DEFAULT_REMOTE_SETTINGS: AppRemoteSettings = {
  defaultVideoQuality: 0, // 0 = Auto (best available)
  enableAudioTab: true,
  showCommunitySection: true,
  autoFetchOnShare: true,
  maintenanceMode: false,
  appNoticeMessage: '',
  facebookUrl: 'https://www.facebook.com/share/1A3LRdQkkb/',
  telegramUrl: 'https://t.me/vBnCZb49IpVlYTJl',
};

let remoteConfigInstance: RemoteConfig | null = null;

function getOrInitRemoteConfig(): RemoteConfig | null {
  if (typeof window === 'undefined') return null;
  if (remoteConfigInstance) return remoteConfigInstance;

  try {
    const app = getApps().length > 0 ? getApp() : initializeApp(firebaseConfig);
    const rc = getRemoteConfig(app);
    rc.settings.minimumFetchIntervalMillis = import.meta.env.DEV ? 10_000 : 3_600_000;
    rc.defaultConfig = {
      default_video_quality: DEFAULT_REMOTE_SETTINGS.defaultVideoQuality,
      enable_audio_tab: DEFAULT_REMOTE_SETTINGS.enableAudioTab,
      show_community_section: DEFAULT_REMOTE_SETTINGS.showCommunitySection,
      auto_fetch_on_share: DEFAULT_REMOTE_SETTINGS.autoFetchOnShare,
      maintenance_mode: DEFAULT_REMOTE_SETTINGS.maintenanceMode,
      app_notice_message: DEFAULT_REMOTE_SETTINGS.appNoticeMessage,
      facebook_url: DEFAULT_REMOTE_SETTINGS.facebookUrl,
      telegram_url: DEFAULT_REMOTE_SETTINGS.telegramUrl,
    };
    remoteConfigInstance = rc;
    return rc;
  } catch {
    return null;
  }
}

export async function fetchAppRemoteSettings(): Promise<AppRemoteSettings> {
  const rc = getOrInitRemoteConfig();
  if (!rc) return DEFAULT_REMOTE_SETTINGS;

  try {
    await fetchAndActivate(rc);
  } catch {
    // Offline or Remote Config template not published yet — fall back to defaults cleanly
  }

  const parsedQuality = Number.parseInt(getString(rc, 'default_video_quality'), 10);
  const validQuality = [0, 2160, 1440, 1080, 720, 480].includes(parsedQuality)
    ? parsedQuality
    : DEFAULT_REMOTE_SETTINGS.defaultVideoQuality;

  const fbUrl = getString(rc, 'facebook_url').trim();
  const tgUrl = getString(rc, 'telegram_url').trim();

  return {
    defaultVideoQuality: validQuality,
    enableAudioTab: getBoolean(rc, 'enable_audio_tab'),
    showCommunitySection: getBoolean(rc, 'show_community_section'),
    autoFetchOnShare: getBoolean(rc, 'auto_fetch_on_share'),
    maintenanceMode: getBoolean(rc, 'maintenance_mode'),
    appNoticeMessage: getString(rc, 'app_notice_message').trim(),
    facebookUrl: /^https?:\/\//i.test(fbUrl) ? fbUrl : DEFAULT_REMOTE_SETTINGS.facebookUrl,
    telegramUrl: /^https?:\/\//i.test(tgUrl) ? tgUrl : DEFAULT_REMOTE_SETTINGS.telegramUrl,
  };
}
