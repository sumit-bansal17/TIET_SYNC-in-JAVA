import { defineConfig } from 'vitest/config';

export default defineConfig({
  test: {
    include: ['backend/tests/{integration,api}/**/*.test.ts'],
    environment: 'node',
    pool: 'forks',
    maxWorkers: 2,
    reporters: ['default', 'json'],
    outputFile: { json: 'test-results/backend-vitest.json' },
  },
});
