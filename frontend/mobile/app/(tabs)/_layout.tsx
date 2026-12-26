import { Tabs } from 'expo-router';
import { ColorValue, Platform, Text } from 'react-native';
import { colors, fonts } from '@/theme/tokens';

function TabEmoji({ emoji, color }: { emoji: string; color: ColorValue }) {
  // Tint via opacity so the active (coral) vs inactive (muted) reads clearly
  // while keeping the emoji's own color.
  return <Text style={{ fontSize: 22, opacity: color === colors.coral ? 1 : 0.45 }}>{emoji}</Text>;
}

export default function TabsLayout() {
  return (
    <Tabs
      screenOptions={{
        headerShown: false,
        tabBarActiveTintColor: colors.coral,
        tabBarInactiveTintColor: colors.muted2,
        tabBarLabelStyle: { fontFamily: fonts.bodyMedium, fontSize: 11 },
        tabBarStyle: {
          backgroundColor: colors.paper,
          borderTopColor: colors.line,
          height: Platform.OS === 'ios' ? 86 : 64,
          paddingTop: 6,
        },
      }}
    >
      <Tabs.Screen
        name="my-hood"
        options={{
          title: 'My Hood',
          tabBarIcon: ({ color }) => <TabEmoji emoji="♾️" color={color} />,
        }}
      />
      <Tabs.Screen
        name="society"
        options={{
          title: 'Society',
          tabBarIcon: ({ color }) => <TabEmoji emoji="🏢" color={color} />,
        }}
      />
      <Tabs.Screen
        name="market"
        options={{
          title: 'Market Place',
          tabBarIcon: ({ color }) => <TabEmoji emoji="🛍️" color={color} />,
        }}
      />
      <Tabs.Screen
        name="services"
        options={{
          title: 'Services',
          tabBarIcon: ({ color }) => <TabEmoji emoji="🧰" color={color} />,
        }}
      />
      <Tabs.Screen
        name="homes"
        options={{
          title: 'Homes',
          tabBarIcon: ({ color }) => <TabEmoji emoji="🏘️" color={color} />,
        }}
      />
    </Tabs>
  );
}
