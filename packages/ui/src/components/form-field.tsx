import * as React from 'react';
import { cn } from '../utils/cn';
import { Input, type InputProps } from './input';

export interface FormFieldProps extends InputProps {
  label: string;
  error?: string;
  containerClassName?: string;
}

export const FormField = React.forwardRef<HTMLInputElement, FormFieldProps>(
  ({ label, error, id, containerClassName, className, ...props }, ref) => {
    return (
      <div className={cn('space-y-1.5', containerClassName)}>
        <label
          htmlFor={id}
          className="block text-sm font-semibold text-obsidian-900 dark:text-obsidian-100"
        >
          {label}
        </label>
        <Input
          ref={ref}
          id={id}
          hasError={Boolean(error)}
          aria-describedby={error && id ? `${id}-error` : undefined}
          className={className}
          {...props}
        />
        {error ? (
          <p id={id ? `${id}-error` : undefined} className="text-xs font-medium text-maroon-700 dark:text-maroon-300">
            {error}
          </p>
        ) : null}
      </div>
    );
  }
);
FormField.displayName = 'FormField';
