import { z } from 'zod';

export const loginSchema = z.object({
  username: z.string().trim().min(1, 'Enter your username.'),
  password: z.string().min(1, 'Enter your password.'),
});
export const signupSchema = z.object({
  name: z.string().trim().min(1, 'Enter your name.'),
  phone: z.string().refine(value => /^\d{10}$/.test(value.replace(/[\s()-]/g, '')), 'Enter a valid 10-digit phone number.'),
  email: z.string().trim().email('Enter a valid email.'),
  password: z.string().min(1, 'Enter a password.'),
  confirmPassword: z.string().min(1, 'Re-enter your password.'),
}).refine(values => values.password === values.confirmPassword, {
  path: ['confirmPassword'], message: 'Passwords do not match.',
});
export type LoginValues = z.infer<typeof loginSchema>;
export type SignupValues = z.infer<typeof signupSchema>;
