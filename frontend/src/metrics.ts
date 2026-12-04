/**
 * Compact metric columns: an icon in the header, the metric's name on hover. Shared by the Posts table and the
 * Post detail history table so both read the same.
 */
export interface MetricIcon {
  icon: string
  label: string
}

export const METRIC_ICONS = {
  reach: { icon: 'pi pi-users', label: 'Reach (accounts reached)' },
  views: { icon: 'pi pi-eye', label: 'Views' },
  likes: { icon: 'pi pi-heart', label: 'Likes' },
  comments: { icon: 'pi pi-comment', label: 'Comments' },
  shares: { icon: 'pi pi-send', label: 'Shares' },
  saves: { icon: 'pi pi-bookmark', label: 'Saves' },
  reposts: { icon: 'pi pi-sync', label: 'Reposts' },
  follows: { icon: 'pi pi-user-plus', label: 'Follows' },
  totalInteractions: { icon: 'pi pi-bolt', label: 'Interactions' },
  profileVisits: { icon: 'pi pi-id-card', label: 'Profile visits' },
} satisfies Record<string, MetricIcon>

export type MetricKey = keyof typeof METRIC_ICONS
