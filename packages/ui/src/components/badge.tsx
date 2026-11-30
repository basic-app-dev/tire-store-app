import * as React from 'react';
import { cva, type VariantProps } from 'class-variance-authority';
import { cn } from '../utils/cn';

export const badgeVariants = cva(
  'inline-flex items-center rounded-full border px-2.5 py-0.5 text-xs font-semibold transition-colors focus:outline-none focus:ring-2 focus:ring-ring focus:ring-offset-2',
  {
    variants: {
      variant: {
        default: 'border-transparent bg-obsidian-950 text-white shadow hover:bg-obsidian-800',
        brand: 'border-transparent bg-brand text-white shadow hover:bg-brand-dark',
        secondary:
          'border-transparent bg-obsidian-100 text-obsidian-900 hover:bg-obsidian-200 dark:bg-obsidian-800 dark:text-white',
        destructive: 'border-transparent bg-maroon-800 text-white shadow hover:bg-maroon-900',
        outline: 'text-obsidian-950 dark:text-white border-obsidian-300 dark:border-obsidian-700',
        success: 'border-transparent bg-emerald-600 text-white shadow hover:bg-emerald-600/80',
        warning: 'border-transparent bg-brand-light text-white shadow hover:bg-brand',
      },
    },
    defaultVariants: {
      variant: 'default',
    },
  }
);

export interface BadgeProps
  extends React.HTMLAttributes<HTMLDivElement>, VariantProps<typeof badgeVariants> {}

export function Badge({ className, variant, ...props }: BadgeProps) {
  return <div className={cn(badgeVariants({ variant }), className)} {...props} />;
}
