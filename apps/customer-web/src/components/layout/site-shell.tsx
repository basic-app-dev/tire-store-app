
'use client';

import type { ReactNode } from 'react';
import { usePathname } from 'next/navigation';

interface SiteShellProps {
  children: ReactNode;
  header: ReactNode;
  footer: ReactNode;
}

export function SiteShell({
  children,
  header,
  footer,
}: SiteShellProps) {
  const pathname = usePathname();

  const isAuthPage =
    pathname === '/login' ||
    pathname === '/signup';

  if (isAuthPage) {
    return <main id="main">{children}</main>;
  }

  return (
    <>
      <a href="#main" className="skip-link">
        Skip to content
      </a>

      {header}

      <main id="main" tabIndex={-1}>
        {children}
      </main>

      {footer}
    </>
  );
}
