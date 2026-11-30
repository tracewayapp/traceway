import { expect, it } from 'vitest';
import { monitoringTarget } from '/home/studio/Work/workspace/traceway/frontend/src/lib/utils/self-monitoring';
it('cloud build TRACEWAY_URL', () => {
	expect(monitoringTarget('431d0330d2ae48fd9bfc1e5a8876fea4@https://cloud.tracewayapp.com/api/report', 'https://cloud.tracewayapp.com'))
		.toEqual({ token: '431d0330d2ae48fd9bfc1e5a8876fea4', baseUrl: 'https://cloud.tracewayapp.com' });
});
