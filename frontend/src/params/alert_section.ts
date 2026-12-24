import type { ParamMatcher } from '@sveltejs/kit';
import { isPageSection } from '$lib/utils/page-sections';

export const match: ParamMatcher = (param) => isPageSection('/notifications', param);
