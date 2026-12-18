export type QueryKnowledgeKind = 'TERM' | 'SQL_EXAMPLE' | 'SKILL';

export interface AiAgentSkill {
  name: string;
  description: string;
  triggers: string[];
  manualOnly: boolean;
}

export interface QueryKnowledgeItem {
  id?: string;
  kind: QueryKnowledgeKind;
  name: string;
  content: string;
  skill?: AiAgentSkill;
  skillPath?: string;
  skillFileError?: string;
  skillFileMissing?: boolean;
  synonyms: string[];
  allDatasources: boolean;
  datasourceIds: string[];
  enabled: boolean;
  revision: number;
  updateTime?: number;
  embeddingStatus?: string;
}

export interface QueryKnowledgeMatches {
  terms: QueryKnowledgeItem[];
  examples: QueryKnowledgeItem[];
  truncated: boolean;
}
