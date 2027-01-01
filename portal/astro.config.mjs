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
        {label: 'Contributor setup', slug: 'developer'}, {label: 'Repository layout', slug: 'developer/repository-layout'}, {label: 'Architecture', slug: 'developer/architecture'},
        {label: 'Data contracts', slug: 'developer/data-model'}, {label: 'Tests & release', slug: 'developer/testing-release'}, {label: 'Beta readiness', slug: 'developer/beta-readiness'}, {label: 'First phone trial', slug: 'developer/first-phone-trial'}
      ]},
      { label: 'Capture & reconstruction research', collapsed: true, items: [
        {label: 'Research overview', slug: 'developer/research'},
        {label: 'Capture and replay', collapsed: true, items: [
          {label: 'Capture format', slug: 'developer/capture-format'},
          {label: 'Depth cloud export', slug: 'developer/capture-cloud'},
          {label: 'Camera video extraction', slug: 'developer/capture-video'},
          {label: 'IMU replay', slug: 'developer/capture-imu-replay'}
        ]},
        {label: 'Geometry and evaluation', collapsed: true, items: [
          {label: 'Reconstruction benchmark', slug: 'developer/reconstruction-benchmark'},
          {label: 'Real-photo evaluation', slug: 'developer/reconstruction-real-data'},
          {label: 'CID-SIMS native depth', slug: 'developer/reconstruction-cid-sims-native'},
          {label: 'RGB plane sweep', slug: 'developer/reconstruction-plane-sweep'},
          {label: 'Learned depth for phones', slug: 'developer/reconstruction-learned-depth'},
          {label: 'Covariance-aware surfels', slug: 'developer/reconstruction-surfel-filter'},
          {label: 'Wall proposals', slug: 'developer/reconstruction-wall-proposals'},
          {label: 'Walls from observed height', slug: 'developer/reconstruction-observed-walls'},
          {label: 'Which way to walk', slug: 'developer/reconstruction-routes'},
          {label: 'Spatial observation coverage', slug: 'developer/reconstruction-coverage'},
          {label: 'Recorded depth to plan package', slug: 'developer/reconstruct-recording'},
          {label: 'Result envelope', slug: 'developer/reconstruction-artifacts'}
        ]},
        {label: 'Trajectory and localization', collapsed: true, items: [
          {label: 'Rigid alignment', slug: 'developer/reconstruction-alignment'},
          {label: 'Error-state Kalman filter', slug: 'developer/reconstruction-eskf'},
          {label: 'TUM-VI real IMU', slug: 'developer/reconstruction-tumvi-proxy'},
          {label: 'Independent camera constraints', slug: 'developer/reconstruction-stereo-vo'},
          {label: 'Relative camera and inertial filter', slug: 'developer/reconstruction-relative-eskf'},
          {label: 'RGB-D revisits and trajectory correction', slug: 'developer/reconstruction-revisits'}
        ]}
      ]},
      {label: 'Validation', items: [{label: 'Synthetic testing', slug: 'heatmap-validation'}, {label: 'Physical protocol', slug: 'walk-validation'}, {label: 'Performance & memory trials', slug: 'performance-validation'}]}
    ],
  })],
});
