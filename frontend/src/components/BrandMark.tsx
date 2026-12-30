import { cn } from '../lib/cn';

type BrandMarkProps = {
  tone?: 'forest' | 'light' | 'lime';
  size?: number;
  className?: string;
};

export function BrandMark({ tone = 'forest', size = 28, className }: BrandMarkProps) {
  const isLime = tone === 'lime';
  const isLight = tone === 'light';

  const containerStyle = isLime
    ? 'bg-gradient-to-br from-[#0ECB81] to-[#0BA36A] ring-1 ring-[#0ECB81]/35 shadow-[0_2px_10px_rgba(14,203,129,0.28)]'
    : isLight
      ? 'bg-gradient-to-br from-[#1C222B] via-[#12161C] to-[#0B0E11] ring-1 ring-white/15 shadow-[0_2px_12px_rgba(0,0,0,0.4)]'
      : 'bg-gradient-to-br from-[#1B212B] via-[#12161C] to-[#0B0E11] ring-1 ring-white/15 shadow-[0_2px_10px_rgba(0,0,0,0.32)]';

  const leftStroke = isLime ? '#0B0E11' : '#EAECEF';
  const vectorStroke = isLime ? '#0B0E11' : '#0ECB81';

  return (
    <span
      className={cn('inline-grid shrink-0 place-items-center rounded-[26%]', containerStyle, className)}
      style={{ width: size, height: size }}
      aria-hidden="true"
    >
      <svg
        width={Math.round(size * 0.72)}
        height={Math.round(size * 0.72)}
        viewBox="12 12 40 40"
        fill="none"
      >
        <path
          d="M17.5 19.5L31.5 46.5"
          stroke={leftStroke}
          strokeWidth="5"
          strokeLinecap="round"
        />
        <path
          d="M31.5 46.5L47.5 18.5"
          stroke={vectorStroke}
          strokeWidth="5"
          strokeLinecap="round"
        />
        <path
          d="M39 18.5H47.5V27"
          stroke={vectorStroke}
          strokeWidth="4.2"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      </svg>
    </span>
  );
}
