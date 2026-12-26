'use client';

import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { ApiError } from '@/lib/api';
import { getToken, subscribe } from '@/lib/session';

function makeQueryClient() {
  return new QueryClient({
    defaultOptions: {
      queries: {
        // Retry what can fix itself: the rate limit (refills in about a second) and one blip.
        retry: (failures, error) => {
          const status = error instanceof ApiError ? error.status : -1;
          if (status === 429) return failures < 2;
          return (status === 0 || status >= 500) && failures < 1;
        },
        retryDelay: 1200,
      },
    },
  });
}

export function Providers({ children }: { children: React.ReactNode }) {
  const [client] = useState(makeQueryClient);

  // Cached data belongs to one account: drop it as soon as the token changes.
  useEffect(() => {
    let token = getToken();
    return subscribe(() => {
      if (getToken() === token) return;
      token = getToken();
      client.clear();
    });
  }, [client]);

  return <QueryClientProvider client={client}>{children}</QueryClientProvider>;
}
