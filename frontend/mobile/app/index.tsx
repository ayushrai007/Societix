import { Redirect } from 'expo-router';

/** Entry route: send the user into the tab navigator's first tab. */
export default function Index() {
  return <Redirect href="/my-hood" />;
}
