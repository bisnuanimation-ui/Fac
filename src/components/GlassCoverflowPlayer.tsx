import {useMemo, useState} from 'react';
import {
  Disc3,
  Film,
  ListMusic,
  MoreHorizontal,
  Music,
  Pause,
  Play,
  Plus,
  SkipBack,
  SkipForward,
  SlidersHorizontal,
  Volume2,
  VolumeX,
} from 'lucide-react';

export interface CoverflowCardItem {
  id: string;
  title: string;
  subtitle: string;
  thumbnailUrl: string | null;
  isAudioOnly: boolean;
  durationSec: number;
  globalIndex: number;
}

interface GlassCoverflowPlayerProps {
  items: CoverflowCardItem[];
  currentIndex: number;
  isPlaying: boolean;
  currentTime: number;
  duration: number;
  isMuted: boolean;
  accent: string;
  isLight?: boolean;
  onSelectIndex: (globalIndex: number, openPlayer?: boolean) => void;
  onTogglePlay: () => void;
  onPrev: () => void;
  onNext: () => void;
  onToggleMute: () => void;
  onOpenQueue: () => void;
  onOpenTools: () => void;
  onAddMedia: () => void;
}

const AMBIENT_PALETTES = [
  {
    bg: 'radial-gradient(ellipse 85% 75% at 50% 25%, rgba(112, 34, 78, 0.62) 0%, rgba(44, 14, 34, 0.72) 48%, rgba(15, 8, 16, 0.94) 100%)',
    glow: 'rgba(219, 76, 138, 0.28)',
    cardGrad: 'linear-gradient(155deg, #5a1d3e 0%, #24101d 60%, #110a10 100%)',
  },
  {
    bg: 'radial-gradient(ellipse 85% 75% at 50% 28%, rgba(14, 116, 134, 0.56) 0%, rgba(12, 46, 58, 0.74) 50%, rgba(9, 14, 18, 0.95) 100%)',
    glow: 'rgba(56, 189, 248, 0.28)',
    cardGrad: 'linear-gradient(155deg, #0d5061 0%, #0f252e 60%, #091217 100%)',
  },
  {
    bg: 'radial-gradient(ellipse 85% 75% at 50% 26%, rgba(84, 70, 56, 0.58) 0%, rgba(36, 31, 28, 0.78) 50%, rgba(14, 13, 12, 0.96) 100%)',
    glow: 'rgba(214, 179, 130, 0.22)',
    cardGrad: 'linear-gradient(155deg, #4b3d30 0%, #231e1b 60%, #12100f 100%)',
  },
  {
    bg: 'radial-gradient(ellipse 85% 75% at 50% 26%, rgba(12, 112, 74, 0.55) 0%, rgba(12, 44, 34, 0.76) 50%, rgba(8, 14, 12, 0.96) 100%)',
    glow: 'rgba(0, 214, 91, 0.25)',
    cardGrad: 'linear-gradient(155deg, #0d563c 0%, #0e2820 60%, #08120f 100%)',
  },
  {
    bg: 'radial-gradient(ellipse 85% 75% at 50% 26%, rgba(72, 62, 108, 0.56) 0%, rgba(28, 24, 48, 0.76) 50%, rgba(11, 10, 18, 0.96) 100%)',
    glow: 'rgba(139, 92, 246, 0.24)',
    cardGrad: 'linear-gradient(155deg, #3e3564 0%, #1b1730 60%, #0d0b17 100%)',
  },
];

function formatCompact(sec: number): string {
  if (!Number.isFinite(sec) || sec <= 0) return '00:00';
  const total = Math.floor(sec);
  const m = Math.floor(total / 60);
  const s = total % 60;
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

export function GlassCoverflowPlayer({
  items,
  currentIndex,
  isPlaying,
  currentTime,
  duration,
  isMuted,
  accent,
  isLight = false,
  onSelectIndex,
  onTogglePlay,
  onPrev,
  onNext,
  onToggleMute,
  onOpenQueue,
  onOpenTools,
  onAddMedia,
}: GlassCoverflowPlayerProps) {
  const [focusedPos, setFocusedPos] = useState(0);

  const hasMedia = items.length > 0;
  const activePos = useMemo(() => {
    if (!hasMedia) return 0;
    const playingIdx = items.findIndex((it) => it.globalIndex === currentIndex);
    if (playingIdx >= 0) return playingIdx;
    return Math.min(Math.max(0, focusedPos), items.length - 1);
  }, [hasMedia, items, currentIndex, focusedPos]);

  const activeItem = hasMedia ? items[activePos] : null;
  const palette = AMBIENT_PALETTES[activePos % AMBIENT_PALETTES.length];
  const progressPct =
    duration > 0 ? Math.min(100, Math.max(0, (currentTime / duration) * 100)) : 0;

  // Build visible 5-card coverflow slots (-2, -1, 0, +1, +2)
  const slots = useMemo(() => {
    if (!hasMedia) {
      return [
        {offset: -2, key: 'demo-m2', title: 'Offline Audio', subtitle: 'Lossless & MP3', palIdx: 2, isAudio: true},
        {offset: -1, key: 'demo-m1', title: '4K Cinema', subtitle: 'Ultra HD Ready', palIdx: 1, isAudio: false},
        {offset: 0, key: 'demo-0', title: 'Now Playing', subtitle: 'Add videos or music', palIdx: 0, isAudio: false},
        {offset: 1, key: 'demo-1', title: 'Background Mode', subtitle: 'Screen-off audio', palIdx: 3, isAudio: true},
        {offset: 2, key: 'demo-2', title: 'Saved Library', subtitle: 'Phone & SD Card', palIdx: 4, isAudio: false},
      ];
    }
    const maxRange = Math.min(2, Math.floor((items.length - 1) / 2));
    const list: Array<{offset: number; item: CoverflowCardItem; listPos: number}> = [];
    if (items.length === 1) {
      list.push({offset: 0, item: items[0], listPos: 0});
    } else if (items.length === 2) {
      const other = (activePos + 1) % 2;
      list.push({offset: 0, item: items[activePos], listPos: activePos});
      list.push({offset: 1, item: items[other], listPos: other});
    } else {
      for (let offset = -maxRange; offset <= maxRange; offset++) {
        const idx = (activePos + offset + items.length) % items.length;
        list.push({offset, item: items[idx], listPos: idx});
      }
      // Ensure 5 cards look balanced when length is 3 or 4 by skipping duplicates cleanly
      const seen = new Set<number>();
      return list.filter((entry) => {
        if (seen.has(entry.listPos)) return false;
        seen.add(entry.listPos);
        return true;
      });
    }
    return list;
  }, [hasMedia, items, activePos]);

  const cardTransformStyle = (offset: number) => {
    const abs = Math.abs(offset);
    const tx =
      offset === 0
        ? 0
        : offset === -1
          ? -112
          : offset === 1
            ? 112
            : offset === -2
              ? -198
              : 198;
    const scale = offset === 0 ? 1 : abs === 1 ? 0.84 : 0.7;
    const rotateY = offset === 0 ? 0 : offset < 0 ? 14 : -14;
    const opacity = offset === 0 ? 1 : abs === 1 ? 0.88 : 0.62;
    const zIndex = 30 - abs * 10;
    return {
      transform: `translate3d(${tx}px, ${abs * 6}px, ${-abs * 70}px) rotateY(${rotateY}deg) scale(${scale})`,
      opacity,
      zIndex,
      filter: abs >= 2 ? 'brightness(0.75)' : abs === 1 ? 'brightness(0.88)' : 'none',
    };
  };

  return (
    <section
      style={{background: palette.bg}}
      className="relative w-full rounded-[28px] overflow-hidden border border-white/10 px-3 sm:px-6 pt-7 pb-6 transition-colors duration-500"
    >
      {/* Ambient artwork blur behind coverflow */}
      {activeItem?.thumbnailUrl && (
        <img
          src={activeItem.thumbnailUrl}
          alt=""
          aria-hidden="true"
          className="pointer-events-none absolute inset-0 w-full h-full object-cover scale-125 blur-[52px] opacity-35"
        />
      )}
      <div
        aria-hidden="true"
        style={{
          background: `radial-gradient(circle at 50% 42%, ${palette.glow} 0%, transparent 62%)`,
        }}
        className="pointer-events-none absolute inset-0"
      />

      {/* 3D Glass Coverflow Stage */}
      <div className="coverflow-stage relative h-[238px] sm:h-[268px] flex items-center justify-center overflow-hidden">
        {!hasMedia
          ? (
              slots as Array<{
                offset: number;
                key: string;
                title: string;
                subtitle: string;
                palIdx: number;
                isAudio: boolean;
              }>
            ).map((slot) => {
              const isCenter = slot.offset === 0;
              const slotPal = AMBIENT_PALETTES[slot.palIdx % AMBIENT_PALETTES.length];
              return (
                <button
                  key={slot.key}
                  type="button"
                  onClick={onAddMedia}
                  style={cardTransformStyle(slot.offset)}
                  className="coverflow-card absolute w-[166px] sm:w-[196px] h-[214px] sm:h-[244px] rounded-[22px] overflow-hidden border border-white/18 shadow-2xl flex flex-col cursor-pointer text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-white/60"
                >
                  <div
                    style={{background: slotPal.cardGrad}}
                    className="flex-1 w-full flex flex-col items-center justify-center gap-2 relative p-4"
                  >
                    {isCenter ? (
                      <div className="w-12 h-12 rounded-2xl bg-white/15 backdrop-blur-md border border-white/25 flex items-center justify-center">
                        <Plus className="w-6 h-6 text-white" />
                      </div>
                    ) : slot.isAudio ? (
                      <Disc3 className="w-12 h-12 text-white/70" />
                    ) : (
                      <Film className="w-11 h-11 text-white/65" />
                    )}
                    <span className="text-[11px] font-medium text-white/70 tracking-wide">
                      {isCenter ? 'Tap to load media' : slot.subtitle}
                    </span>
                  </div>
                  <div className="bg-black/45 backdrop-blur-md border-t border-white/10 px-3 py-2.5 text-center">
                    <p className="text-[13px] font-semibold text-white truncate">{slot.title}</p>
                    <p className="text-[11px] text-white/60 truncate mt-0.5">{slot.subtitle}</p>
                  </div>
                </button>
              );
            })
          : (slots as Array<{offset: number; item: CoverflowCardItem; listPos: number}>).map(
              ({offset, item, listPos}) => {
                const isCenter = offset === 0;
                const itemPal = AMBIENT_PALETTES[listPos % AMBIENT_PALETTES.length];
                return (
                  <button
                    key={item.id}
                    type="button"
                    onClick={() => {
                      setFocusedPos(listPos);
                      onSelectIndex(item.globalIndex, isCenter);
                    }}
                    style={cardTransformStyle(offset)}
                    className="coverflow-card absolute w-[166px] sm:w-[196px] h-[214px] sm:h-[244px] rounded-[22px] overflow-hidden border border-white/20 shadow-2xl flex flex-col cursor-pointer text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-white/60"
                  >
                    <div
                      style={{background: itemPal.cardGrad}}
                      className="flex-1 w-full relative overflow-hidden flex items-center justify-center"
                    >
                      {item.thumbnailUrl ? (
                        <img
                          src={item.thumbnailUrl}
                          alt={item.title}
                          referrerPolicy="no-referrer"
                          className="w-full h-full object-cover"
                        />
                      ) : item.isAudioOnly ? (
                        <div className="w-20 h-20 rounded-full bg-black/35 border border-white/15 flex items-center justify-center">
                          <Disc3
                            style={{color: isCenter ? accent : 'rgba(255,255,255,0.75)'}}
                            className={`w-12 h-12 ${isCenter && isPlaying ? 'spin-slow' : ''}`}
                          />
                        </div>
                      ) : (
                        <Film className="w-12 h-12 text-white/65" />
                      )}
                      {isCenter && (
                        <div className="absolute inset-x-0 bottom-0 h-14 bg-gradient-to-t from-black/65 to-transparent pointer-events-none" />
                      )}
                    </div>
                    <div className="bg-[#18161a]/75 backdrop-blur-xl border-t border-white/10 px-3 py-2.5 text-center">
                      <p className="text-[13px] font-semibold text-white truncate">{item.title}</p>
                      <p className="text-[11px] text-white/60 truncate mt-0.5 tabular-nums">
                        {item.subtitle}
                      </p>
                    </div>
                  </button>
                );
              }
            )}
      </div>

      {/* Signature Floating Glassmorphic Transport Bar (Matches Reference Images 1, 3, 7) */}
      <div className="relative z-40 mt-5 max-w-[660px] mx-auto">
        <div
          className={`${isLight ? 'glass-pill-light text-slate-900' : 'glass-pill text-white'} rounded-full px-3 sm:px-4 py-2 flex items-center gap-2 sm:gap-3`}
        >
          {/* Left: Prev / Play-Pause / Next */}
          <div className="flex items-center gap-0.5 sm:gap-1 shrink-0">
            <button
              type="button"
              onClick={hasMedia ? onPrev : onAddMedia}
              aria-label="Previous"
              className="w-9 h-9 rounded-full flex items-center justify-center hover:bg-white/12 active:scale-95 transition cursor-pointer"
            >
              <SkipBack className="w-[17px] h-[17px] fill-current" />
            </button>
            <button
              type="button"
              onClick={hasMedia ? onTogglePlay : onAddMedia}
              aria-label={isPlaying ? 'Pause' : 'Play'}
              className="w-10 h-10 rounded-full flex items-center justify-center hover:bg-white/15 active:scale-95 transition cursor-pointer"
            >
              {isPlaying && hasMedia ? (
                <Pause className="w-[19px] h-[19px] fill-current" />
              ) : (
                <Play className="w-[19px] h-[19px] fill-current ml-0.5" />
              )}
            </button>
            <button
              type="button"
              onClick={hasMedia ? onNext : onAddMedia}
              aria-label="Next"
              className="w-9 h-9 rounded-full flex items-center justify-center hover:bg-white/12 active:scale-95 transition cursor-pointer"
            >
              <SkipForward className="w-[17px] h-[17px] fill-current" />
            </button>
          </div>

          {/* Center: Embedded Dark Now-Playing Capsule with Equalizer + Hairline Progress */}
          <button
            type="button"
            onClick={() => {
              if (activeItem) {
                onSelectIndex(activeItem.globalIndex, true);
              } else {
                onAddMedia();
              }
            }}
            className="flex-1 min-w-0 bg-black/55 hover:bg-black/68 transition rounded-2xl px-2.5 py-1.5 flex items-center gap-2.5 text-left relative overflow-hidden border border-white/10 cursor-pointer"
          >
            <div className="w-8 h-8 rounded-lg bg-white/10 overflow-hidden flex items-center justify-center shrink-0">
              {activeItem?.thumbnailUrl ? (
                <img
                  src={activeItem.thumbnailUrl}
                  alt={activeItem.title}
                  className="w-full h-full object-cover"
                />
              ) : (
                <Music style={{color: accent}} className="w-4 h-4" />
              )}
            </div>
            <div className="min-w-0 flex-1">
              <p className="text-[12px] font-semibold text-white truncate leading-tight">
                {activeItem ? activeItem.title : 'Ready to play'}
              </p>
              <p className="text-[10px] text-white/60 truncate leading-tight mt-0.5 tabular-nums">
                {activeItem
                  ? `${formatCompact(currentTime)} / ${formatCompact(duration || activeItem.durationSec)}`
                  : 'Tap to add videos or music'}
              </p>
            </div>
            <div className="hidden sm:flex items-center gap-2 shrink-0 pr-0.5">
              {isPlaying && activeItem ? (
                <div className="flex items-end gap-[2px] h-3.5">
                  <span style={{backgroundColor: '#FFFFFF'}} className="w-[2.5px] h-full rounded-full eq-bar-1" />
                  <span style={{backgroundColor: '#FFFFFF'}} className="w-[2.5px] h-full rounded-full eq-bar-2" />
                  <span style={{backgroundColor: '#FFFFFF'}} className="w-[2.5px] h-full rounded-full eq-bar-3" />
                </div>
              ) : (
                <MoreHorizontal className="w-4 h-4 text-white/55" />
              )}
            </div>
            {/* Ultra-thin white progress line along bottom edge */}
            <div className="absolute bottom-0 left-0 right-0 h-[2px] bg-white/10">
              <div
                style={{width: `${progressPct}%`}}
                className="h-full bg-white transition-[width] duration-200"
              />
            </div>
          </button>

          {/* Right: Queue / EQ Tools / Volume */}
          <div className="flex items-center gap-0.5 shrink-0">
            <button
              type="button"
              onClick={onOpenQueue}
              aria-label="Queue"
              className="hidden sm:flex w-9 h-9 rounded-full items-center justify-center hover:bg-white/12 transition cursor-pointer"
            >
              <ListMusic className="w-[17px] h-[17px]" />
            </button>
            <button
              type="button"
              onClick={onOpenTools}
              aria-label="Audio controls"
              className="hidden sm:flex w-9 h-9 rounded-full items-center justify-center hover:bg-white/12 transition cursor-pointer"
            >
              <SlidersHorizontal className="w-[16px] h-[16px]" />
            </button>
            <button
              type="button"
              onClick={onToggleMute}
              aria-label={isMuted ? 'Unmute' : 'Mute'}
              className="w-9 h-9 rounded-full flex items-center justify-center hover:bg-white/12 transition cursor-pointer"
            >
              {isMuted ? <VolumeX className="w-[17px] h-[17px] text-[#F43F5E]" /> : <Volume2 className="w-[17px] h-[17px]" />}
            </button>
          </div>
        </div>
      </div>
    </section>
  );
}
