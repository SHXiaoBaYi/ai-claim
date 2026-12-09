import request from './request';
import type { PageQuery, PageResult } from '@/types/api';
import { getToken } from '@/utils/auth';
import { withBase } from '@/utils/basePath';

export type ClaimCase = {
  id: number;
  conversationId?: string;
  senderId?: string;
  senderName?: string;
  status?: string;
  customerName?: string;
  customerPhone?: string;
  customerAddress?: string;
  memberNo?: string;
  customerType?: string;
  consumeSummary?: string;
  productCategory?: string;
  productGroup?: string;
  productName?: string;
  productSpec?: string;
  storeName?: string;
  purchaseDate?: string;
  orderNo?: string;
  logisticsNo?: string;
  logisticsSummary?: string;
  symptom?: string;
  symptomCategory?: string;
  symptomCode?: string;
  cookingMethod?: string;
  customerDemand?: string;
  sopTitle?: string;
  recommendation?: string;
  recommendationBasis?: string;
  createTime?: string;
  updateTime?: string;
};

export type ClaimMessage = {
  id: number;
  roleName?: string;
  msgType?: string;
  content?: string;
  createTime?: string;
};

export type ClaimEvidence = {
  id: number;
  fileType?: string;
  fileName?: string;
  fileSize?: number;
  createTime?: string;
};

export type ClaimHistory = {
  id: number;
  sourceYear?: string;
  sourceFile?: string;
  complaintDate?: string;
  purchaseDate?: string;
  complaintType?: string;
  storeName?: string;
  customerName?: string;
  customerPhone?: string;
  customerAddress?: string;
  complaintContent?: string;
  productCategory?: string;
  productGroup?: string;
  productName?: string;
  symptomBrief?: string;
  symptomCategory?: string;
  claimOpinion?: string;
  claimProduct?: string;
  judgment?: string;
  thirdPartyAmount?: string;
  fundAmount?: string;
  dutyAmount?: string;
  freight?: string;
  resultText?: string;
  adminResult?: string;
  dutyDept?: string;
  handlerName?: string;
  manualEdited?: number;
};

export type ClaimArchiveDetail = {
  archive: ClaimCase;
  messages: ClaimMessage[];
  evidences: ClaimEvidence[];
  similarCases: ClaimHistory[];
  decisions?: ClaimAdviceDecision[];
};

export type ClaimAdviceDecision = {
  id: number;
  decision?: string;
  originalAdvice?: string;
  finalAdvice?: string;
  deciderName?: string;
  symptomCategory?: string;
  productGroup?: string;
  createTime?: string;
};

export type ClaimSopNode = {
  id: number;
  nodeCode: string;
  parentCode?: string;
  nodeType: string;
  title: string;
  content?: string;
  keywords?: string;
  sortOrder?: number;
  children?: ClaimSopNode[];
};

export type ClaimRobot = {
  clientId?: string;
  clientSecretMasked?: string;
  hasClientSecret?: boolean;
  robotCode?: string;
  enabled?: number;
  connected?: boolean;
};

export type ClaimImportResult = {
  inserted: number;
  updated: number;
  skipped: number;
  message?: string;
};

export function getClaimArchiveListApi(data: PageQuery & Record<string, unknown>) {
  return request.post<unknown, PageResult<ClaimCase>>('/claim/archive/list', data);
}

export function getClaimArchiveApi(id: number) {
  return request.get<unknown, ClaimArchiveDetail>(`/claim/archive/${id}`);
}

export function updateClaimArchiveApi(data: ClaimCase) {
  return request.put('/claim/archive', data);
}

export function recommendClaimArchiveApi(id: number) {
  return request.post<unknown, ClaimCase>(`/claim/archive/${id}/recommend`);
}

export function deleteClaimArchiveApi(id: number) {
  return request.delete(`/claim/archive/${id}`);
}

export function getClaimSopTreeApi() {
  return request.get<unknown, ClaimSopNode[]>('/claim/sop/tree');
}

export function getClaimLawApi() {
  return request.get<unknown, { text?: string }>('/claim/law');
}

export function saveClaimLawApi(text: string) {
  return request.put('/claim/law', { text });
}

export function saveClaimSopApi(data: Partial<ClaimSopNode> & { id?: number }, creating: boolean) {
  return creating ? request.post('/claim/sop', data) : request.put('/claim/sop', data);
}

export function deleteClaimSopApi(id: number) {
  return request.delete(`/claim/sop/${id}`);
}

export function getClaimHistoryListApi(data: PageQuery & Record<string, unknown>) {
  return request.post<unknown, PageResult<ClaimHistory>>('/claim/history/list', data);
}

export function updateClaimHistoryApi(data: ClaimHistory) {
  return request.put('/claim/history', data);
}

export function importClaimHistoryApi() {
  return request.post<unknown, ClaimImportResult>('/claim/history/import');
}

export function getClaimRobotApi() {
  return request.get<unknown, ClaimRobot>('/claim/robot');
}

export function saveClaimRobotApi(data: {
  clientId?: string;
  clientSecret?: string;
  robotCode?: string;
  enabled?: number;
}) {
  return request.put('/claim/robot', data);
}

export function testClaimRobotApi(data: { clientId?: string; clientSecret?: string }) {
  return request.post('/claim/robot/test', data);
}

export async function openClaimEvidence(id: number) {
  const response = await fetch(withBase(`/api/claim/archive/evidence/${id}`), {
    headers: { Authorization: `Bearer ${getToken() || ''}` },
  });
  if (!response.ok) {
    throw new Error('证据下载失败');
  }
  const blob = await response.blob();
  const url = URL.createObjectURL(blob);
  window.open(url, '_blank');
}

export type ClaimRefCase = {
  id: number;
  score: string;
  kind: string;
  source?: string;
  complaintDate?: string;
  customerName?: string;
  productName?: string;
  symptomBrief?: string;
  claimOpinion?: string;
  judgment?: string;
  resultText?: string;
};

export type ClaimRefPage = {
  symptom?: string;
  symptomCategory?: string;
  productGroup?: string;
  tabs: { score: string; cases: ClaimRefCase[] }[];
};

export function getClaimRefsApi(token: string) {
  return request.get<unknown, ClaimRefPage>(`/claim/refs/${encodeURIComponent(token)}`);
}

export type ClaimAdvicePage = {
  customerName?: string;
  productName?: string;
  symptom?: string;
  symptomCategory?: string;
  productGroup?: string;
  recommendation?: string;
  law?: string;
  decision?: string;
  hasRefs?: boolean;
};

export function getClaimAdviceApi(token: string) {
  return request.get<unknown, ClaimAdvicePage>(`/claim/advice/${encodeURIComponent(token)}`);
}

export function adoptClaimAdviceApi(token: string) {
  return request.post<unknown, ClaimAdvicePage>(`/claim/advice/${encodeURIComponent(token)}/adopt`);
}

export function redoClaimAdviceApi(token: string) {
  return request.post<unknown, ClaimAdvicePage>(`/claim/advice/${encodeURIComponent(token)}/redo`);
}

export function editClaimAdviceApi(
  token: string,
  data: { nature: string; actions: string; plan: string; script: string },
) {
  return request.post<unknown, ClaimAdvicePage>(`/claim/advice/${encodeURIComponent(token)}/partial`, data);
}

export type ClaimMineBootstrap = {
  corpId?: string;
  agentId?: string;
  clientId?: string;
  robotCode?: string;
  timeStamp?: string;
  nonceStr?: string;
  signature?: string;
  url?: string;
  oauthUrl?: string;
};

export type ClaimMineItem = {
  id: number;
  status?: string;
  statusLabel?: string;
  customerName?: string;
  productName?: string;
  symptom?: string;
  symptomCategory?: string;
  recommendationBrief?: string;
  adviceToken?: string;
  updateTime?: string;
  followText?: string;
  followScheme?: string;
};

export type ClaimMinePage = {
  session?: string;
  senderId?: string;
  robotCode?: string;
  items?: ClaimMineItem[];
};

export type ClaimMineDetail = {
  id: number;
  status?: string;
  statusLabel?: string;
  customerName?: string;
  productName?: string;
  storeName?: string;
  symptom?: string;
  symptomCategory?: string;
  recommendation?: string;
  adviceToken?: string;
  followText?: string;
  followScheme?: string;
};

export type ClaimMineAuth = {
  authCode?: string;
  mode?: 'corp' | 'oauth' | string;
  session?: string;
};

export function getClaimMineBootstrapApi(url: string) {
  return request.get<unknown, ClaimMineBootstrap>('/claim/mine/bootstrap', {
    params: { url },
  });
}

export function openClaimMineApi(data: ClaimMineAuth) {
  return request.post<unknown, ClaimMinePage>('/claim/mine/open', data);
}

export function getClaimMineDetailApi(id: number, data: ClaimMineAuth) {
  return request.post<unknown, ClaimMineDetail>(`/claim/mine/${id}`, data);
}

export type ClaimMineFollow = {
  id?: number;
  reply?: string;
  pushed?: boolean;
  followText?: string;
  followScheme?: string;
  tip?: string;
};

export function followClaimMineApi(id: number, data: ClaimMineAuth) {
  return request.post<unknown, ClaimMineFollow>(`/claim/mine/${id}/follow`, data);
}
