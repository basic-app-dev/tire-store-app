import Image from 'next/image';
import Link from 'next/link';
import { cn } from '@tire-store/ui';

export interface BrandLogoProps {
  className?: string;
  showWordmark?: boolean;
  onClick?: () => void;
}

export function BrandLogo({ className, showWordmark = true, onClick }: BrandLogoProps) {
  return (
    <Link
      href="/"
      onClick={onClick}
      className={cn('inline-flex items-center gap-2.5 text-obsidian-950', className)}
    >
      <Image
        src="/images/carzoneauto-logo.png"
        alt="CarZoneAuto logo"
        width={68}
        height={30}
        priority
        className="h-7 w-auto object-contain"
      />
      {showWordmark ? (
        <span className="text-lg font-extrabold tracking-tight text-obsidian-950">
          CarZone<span className="text-brand">Auto</span>
        </span>
      ) : null}
    </Link>
  );
}
