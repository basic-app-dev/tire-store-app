import type { Metadata } from 'next';
import './globals.css';
import { Providers } from './providers';
import { SiteHeader } from '@/components/site-header';
import { SiteFooter } from '@/components/site-footer';
import { SiteShell } from '@/components/site-shell';

export const metadata: Metadata = {
  title: 'Steven Mechanics | Tires & automotive care',
  description:
    'Explore tires and automotive services in the Steven Mechanics website demonstration.',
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
