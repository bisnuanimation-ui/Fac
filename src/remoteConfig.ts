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
  latestVersionCode: number;
  updateUrl: string;
  notificationId: string;
  notificationTitle: string;
  notificationMessage: string;
  notificationActionUrl: string;
}

export const DEFAULT_REMOTE_SETTINGS: AppRemoteSettings = {
  defaultVideoQuality: 0,
  enableAudioTab: true,
  showCommunitySection: true,
  autoFetchOnShare: true,
  maintenanceMode: false,
  appNoticeMessage: '',
  facebookUrl: 'https://www.facebook.com/share/1975P8FMhF/',
  telegramUrl: 'https://t.me/vBnCZb49IpVlYTJl',
  latestVersionCode: 1,
  updateUrl: 'https://t.me/vBnCZb49IpVlYTJl',
  notificationId: '',
  notificationTitle: '',
  notificationMessage: '',
  notificationActionUrl: '',
};

const LAST_REMOTE_NOTIF_KEY = 'local_downloader_last_remote_notif_id';
let remoteConfigInstance: RemoteConfig | null = null;

function getOrInitRemoteConfig(): RemoteConfig | null {
  if (typeof window === 'undefined') return null;
  if (remoteConfigInstance) return remoteConfigInstance;

  try {
    const app = getApps().length > 0 ? getApp() : initializeApp(firebaseConfig);
    const rc = getRemoteConfig(app);
    rc.settings.minimumFetchIntervalMillis = import.meta.env.DEV ? 10_000 : 300_000;
    rc.defaultConfig = {
      default_video_quality: DEFAULT_REMOTE_SETTINGS.defaultVideoQuality,
      enable_audio_tab: DEFAULT_REMOTE_SETTINGS.enableAudioTab,
      show_community_section: DEFAULT_REMOTE_SETTINGS.showCommunitySection,
      auto_fetch_on_share: DEFAULT_REMOTE_SETTINGS.autoFetchOnShare,
      maintenance_mode: DEFAULT_REMOTE_SETTINGS.maintenanceMode,
      app_notice_message: DEFAULT_REMOTE_SETTINGS.appNoticeMessage,
      facebook_url: DEFAULT_REMOTE_SETTINGS.facebookUrl,
      telegram_url: DEFAULT_REMOTE_SETTINGS.telegramUrl,
      latest_version_code: DEFAULT_REMOTE_SETTINGS.latestVersionCode,
      update_url: DEFAULT_REMOTE_SETTINGS.updateUrl,
      notification_id: DEFAULT_REMOTE_SETTINGS.notificationId,
      notification_title: DEFAULT_REMOTE_SETTINGS.notificationTitle,
      notification_message: DEFAULT_REMOTE_SETTINGS.notificationMessage,
      notification_action_url: DEFAULT_REMOTE_SETTINGS.notificationActionUrl,
    };
    remoteConfigInstance = rc;
    return rc;
  } catch {
    return null;
  }
}

export async function triggerRemoteNotificationIfNew(settings: AppRemoteSettings) {
  if (!settings.notificationId || !settings.notificationMessage) return;
  try {
    const lastId = window.localStorage.getItem(LAST_REMOTE_NOTIF_KEY) || '';
    if (settings.notificationId === lastId) return;
    window.localStorage.setItem(LAST_REMOTE_NOTIF_KEY, settings.notificationId);

    if (typeof Notification !== 'undefined' && Notification.permission === 'granted') {
      const title = settings.notificationTitle || 'local downloader';
      if ('serviceWorker' in navigator) {
        const reg = await navigator.serviceWorker.ready;
        await reg.showNotification(title, {
          body: settings.notificationMessage,
          icon: '/app-logo.jpg',
          badge: '/app-logo.jpg',
          silent: true,
        });
      } else {
        new Notification(title, {
          body: settings.notificationMessage,
          icon: '/app-logo.jpg',
          silent: true,
        });
      }
    }
  } catch {
    // Ignore storage/notification errors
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

  const parsedVersion = Number.parseInt(getString(rc, 'latest_version_code'), 10);
  const fbUrl = getString(rc, 'facebook_url').trim();
  const tgUrl = getString(rc, 'telegram_url').trim();
  const updateUrl = getString(rc, 'update_url').trim();
  const actionUrl = getString(rc, 'notification_action_url').trim();

  const settings: AppRemoteSettings = {
    defaultVideoQuality: validQuality,
    enableAudioTab: getBoolean(rc, 'enable_audio_tab'),
    showCommunitySection: getBoolean(rc, 'show_community_section'),
    autoFetchOnShare: getBoolean(rc, 'auto_fetch_on_share'),
    maintenanceMode: getBoolean(rc, 'maintenance_mode'),
    appNoticeMessage: getString(rc, 'app_notice_message').trim(),
    facebookUrl: /^https?:\/\//i.test(fbUrl) ? fbUrl : DEFAULT_REMOTE_SETTINGS.facebookUrl,
    telegramUrl: /^https?:\/\//i.test(tgUrl) ? tgUrl : DEFAULT_REMOTE_SETTINGS.telegramUrl,
    latestVersionCode: Number.isFinite(parsedVersion) && parsedVersion > 0 ? parsedVersion : 1,
    updateUrl: /^https?:\/\//i.test(updateUrl) ? updateUrl : DEFAULT_REMOTE_SETTINGS.updateUrl,
    notificationId: getString(rc, 'notification_id').trim(),
    notificationTitle: getString(rc, 'notification_title').trim(),
    notificationMessage: getString(rc, 'notification_message').trim(),
    notificationActionUrl: /^https?:\/\//i.test(actionUrl) ? actionUrl : '',
  };

  void triggerRemoteNotificationIfNew(settings);
  return settings;
}
