const { automotiveTokens } = require('./tokens');

/** @type {import('tailwindcss').Config} */
module.exports = {
  darkMode: ['class'],
  content: [],
  theme: {
    extend: {
      colors: {
        ...automotiveTokens.colors,
        brand: {
          DEFAULT: automotiveTokens.colors.maroon[700],
          dark: automotiveTokens.colors.maroon[800],
          light: automotiveTokens.colors.maroon[600],
          muted: automotiveTokens.colors.maroon[50],
        },
        surface: {
          light: '#ffffff',
          muted: automotiveTokens.colors.obsidian[100],
          dark: automotiveTokens.colors.obsidian[900],
          darker: automotiveTokens.colors.obsidian[950],
          card: automotiveTokens.colors.obsidian[800],
        },
      },
      fontFamily: automotiveTokens.fontFamily,
      boxShadow: automotiveTokens.boxShadow,
      borderRadius: automotiveTokens.borderRadius,
    },
  },
  plugins: [],
};
