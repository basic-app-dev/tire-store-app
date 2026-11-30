import type { Metadata } from 'next';
import './globals.css';
import { Providers } from './providers';
import { SiteHeader } from '@/components/layout/site-header';
import { SiteFooter } from '@/components/layout/site-footer';
import { SiteShell } from '@/components/layout/site-shell';

export const metadata: Metadata = {
  title: 'CarZoneAuto | Tires & Automotive Care',
  description:
    'Shop tires, wheels, and book certified automotive maintenance at CarZoneAuto.',
};

export default function RootLayout({ children }: { children: React.ReactNode }) {
  return (
    <html lang="en">
      <body>
        <Providers>
          <SiteShell
            header={<SiteHeader />}
            footer={<SiteFooter />}
          >
            {children}
          </SiteShell>
        </Providers>
      </body>
    </html>
  );
}
