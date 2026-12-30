import { defineConfig } from 'astro/config';
import starlight from '@astrojs/starlight';
export default defineConfig({
  base: process.env.DOCS_BASE || '/',
  integrations: [starlight({
    title: 'WiFi Heatmap',
    logo: { src: './src/assets/logo.svg' },
    description: 'Open-source Android indoor Wi-Fi surveying.',
    social: [{ icon: 'github', label: 'GitHub', href: 'https://github.com/datapagan1/wifi-heatmap' }],
    customCss: ['./src/styles/brand.css'],
    sidebar: [
      { label: 'User guide', items: [
        {label: 'Documentation overview', slug: 'overview'},
        {label: 'Get started', slug: 'user-guide'}, {label: 'Depth-compatible devices', slug: 'user-guide/arcore-depth-devices'}, {label: 'Walk & Scan', slug: 'user-guide/walk-and-scan'},
        {label: 'Manual and imported plans', slug: 'user-guide/manual-and-import'},
        {label: 'Read a heatmap', slug: 'user-guide/metrics'}, {label: 'Privacy & recovery', slug: 'user-guide/privacy-and-recovery'},
        {label: 'AR signal view', slug: 'ar-overlay'}
      ]},
      { label: 'Developer & contributor', items: [
        {label: 'Contributor setup', slug: 'developer'}, {label: 'Architecture', slug: 'developer/architecture'},
        {label: 'Data contracts', slug: 'developer/data-model'}, {label: 'Capture format (experimental)', slug: 'developer/capture-format'}, {label: 'Depth cloud export', slug: 'developer/capture-cloud'}, {label: 'Camera video extraction', slug: 'developer/capture-video'}, {label: 'Tests & release', slug: 'developer/testing-release'}, {label: 'Beta readiness', slug: 'developer/beta-readiness'}, {label: 'First phone trial', slug: 'developer/first-phone-trial'}
      ]},
      {label: 'Validation', items: [{label: 'Synthetic testing', slug: 'heatmap-validation'}, {label: 'Physical protocol', slug: 'walk-validation'}, {label: 'Performance & memory trials', slug: 'performance-validation'}]}
    ],
  })],
});
