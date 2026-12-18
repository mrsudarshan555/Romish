// Termux's Node reports process.platform as "android". The brain only knows linux, macOS and Windows, so it is told "linux".
Object.defineProperty(process, 'platform', { value: 'linux' });
