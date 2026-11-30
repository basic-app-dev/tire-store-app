import React from 'react';
import { Stack } from 'expo-router';
import { StatusBar } from 'expo-status-bar';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { SafeAreaProvider } from 'react-native-safe-area-context';

const queryClient = new QueryClient();

export default function EmployeeRootLayout() {
  return (
    <SafeAreaProvider>
      <QueryClientProvider client={queryClient}>
        <StatusBar style="light" />
        <Stack
          screenOptions={{
            headerStyle: { backgroundColor: '#111827' },
            headerTintColor: '#fbbf24',
            headerTitleStyle: { fontWeight: 'bold' },
            contentStyle: { backgroundColor: '#0b1120' },
          }}
        >
          <Stack.Screen name="index" options={{ title: 'Apex Tire — Employee' }} />
        </Stack>
      </QueryClientProvider>
    </SafeAreaProvider>
  );
}
