/** @type {import('next').NextConfig} */
const nextConfig = {
  output: 'standalone',
  transpilePackages: ['@tire-store/ui', '@tire-store/api-client'],
};

export default nextConfig;
