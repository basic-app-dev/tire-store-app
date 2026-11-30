import React from 'react';
import { ScrollView, StyleSheet, Text, View } from 'react-native';

const EMPLOYEE_CAPABILITIES = [
  {
    title: 'Assigned Work Orders',
    detail: 'View store-scoped work_orders and work_order_services assigned to your employee_id.',
  },
  {
    title: 'Service Execution',
    detail: 'Start and complete assigned services (PENDING -> IN_PROGRESS -> COMPLETED).',
  },
  {
    title: 'Appointment Check-In',
    detail: 'Verify customer arrivals and bay assignments at your assigned branch.',
  },
  {
    title: 'Employee Notifications',
    detail: 'Receive real-time assignment and schedule updates.',
  },
];

export default function EmployeeHomeScreen() {
  return (
    <ScrollView contentContainerStyle={styles.container}>
      <View style={styles.heroCard}>
        <Text style={styles.badge}>EMPLOYEE APP · PORT 8082</Text>
        <Text style={styles.title}>Apex Tire — Employee Operations</Text>
        <Text style={styles.subtitle}>
          Independent employee mobile application (@tire-store/employee-mobile). Store-scoped RBAC
          and service execution guards are enforced by the backend.
        </Text>
      </View>

      {EMPLOYEE_CAPABILITIES.map((item) => (
        <View key={item.title} style={styles.card}>
          <Text style={styles.cardTitle}>{item.title}</Text>
          <Text style={styles.cardBody}>{item.detail}</Text>
        </View>
      ))}
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  container: {
    padding: 20,
    gap: 14,
  },
  heroCard: {
    backgroundColor: '#111827',
    borderColor: '#f59e0b',
    borderWidth: 1,
    borderRadius: 12,
    padding: 18,
  },
  badge: {
    color: '#fbbf24',
    fontSize: 11,
    fontWeight: '700',
    letterSpacing: 1,
    marginBottom: 6,
  },
  title: {
    color: '#f8fafc',
    fontSize: 22,
    fontWeight: '700',
  },
  subtitle: {
    color: '#cbd5e1',
    fontSize: 13,
    marginTop: 6,
    lineHeight: 19,
  },
  card: {
    backgroundColor: '#1e293b',
    borderRadius: 10,
    padding: 16,
  },
  cardTitle: {
    color: '#f8fafc',
    fontSize: 16,
    fontWeight: '600',
  },
  cardBody: {
    color: '#94a3b8',
    fontSize: 13,
    marginTop: 4,
    lineHeight: 18,
  },
});
