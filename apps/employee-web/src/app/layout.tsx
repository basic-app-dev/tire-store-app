import type { Metadata } from 'next';
import './globals.css';

export const metadata: Metadata = {
  title: 'CarZoneAuto — Employee & Manager Operations Portal',
  description:
    'Dedicated employee, store manager, and administrator web portal for store operations, inventory, appointments, and work orders.',
};

export default function RootLayout({ children }: { children: React.ReactNode }) {
  return (
    <html lang="en" className="dark">
      <body className="min-h-screen antialiased">{children}</body>
    </html>
  );
}
