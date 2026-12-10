export default {
  name: 'Societix Gate',
  slug: 'societix-gate',
  android: {
    package: 'com.societix.gate',
    googleServicesFile: process.env.SOCIETIX_GOOGLE_SERVICES_FILE,
    allowBackup: false,
  },
  plugins: [
    '@react-native-firebase/app',
    '@react-native-firebase/auth',
    ['expo-sqlite', { useSQLCipher: true }],
    'expo-secure-store',
  ],
};
