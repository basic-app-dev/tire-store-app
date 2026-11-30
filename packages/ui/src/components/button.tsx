import * as React from 'react';
import { cva, type VariantProps } from 'class-variance-authority';
import { cn } from '../utils/cn';

export const buttonVariants = cva(
  'inline-flex items-center justify-center whitespace-nowrap rounded-lg text-sm font-semibold ring-offset-background transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-offset-2 disabled:pointer-events-none disabled:opacity-50 select-none active:scale-[0.98]',
  {
    variants: {
      variant: {
        default:
          'bg-brand text-white hover:bg-brand-dark focus-visible:ring-brand shadow-sm',
        destructive: 'bg-maroon-900 text-white hover:bg-maroon-950 focus-visible:ring-maroon-700 shadow-sm',
        outline:
          'border border-obsidian-300 bg-white hover:bg-obsidian-100 text-obsidian-950 dark:border-obsidian-700 dark:bg-obsidian-900 dark:text-white dark:hover:bg-obsidian-800',
        secondary:
          'bg-obsidian-900 text-white hover:bg-obsidian-800 dark:bg-white dark:text-obsidian-950 dark:hover:bg-obsidian-200',
        ghost:
          'hover:bg-obsidian-100 text-obsidian-700 hover:text-obsidian-950 dark:text-obsidian-300 dark:hover:bg-obsidian-800 dark:hover:text-white',
        link: 'text-brand underline-offset-4 hover:underline dark:text-maroon-300',
      },
      size: {
        default: 'h-10 px-4 py-2',
        sm: 'h-8 rounded-md px-3 text-xs',
        lg: 'h-12 rounded-lg px-8 text-base',
        icon: 'h-10 w-10',
      },
    },
    defaultVariants: {
      variant: 'default',
      size: 'default',
    },
  }
);

export interface ButtonProps
  extends React.ButtonHTMLAttributes<HTMLButtonElement>, VariantProps<typeof buttonVariants> {
  isLoading?: boolean;
}

export const Button = React.forwardRef<HTMLButtonElement, ButtonProps>(
  ({ className, variant, size, isLoading, children, disabled, ...props }, ref) => {
    return (
      <button
        className={cn(buttonVariants({ variant, size, className }))}
        ref={ref}
        disabled={disabled || isLoading}
        {...props}
      >
        {isLoading ? (
          <span className="mr-2 h-4 w-4 animate-spin rounded-full border-2 border-current border-t-transparent" />
        ) : null}
        {children}
      </button>
    );
  }
);
Button.displayName = 'Button';
