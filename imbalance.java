1. Data Analytics
Project 1: Retail Customer Intelligence
RFM segmentation + market-basket analysis + Power BI

Why I recommend it: This is the most balanced DA project in your list: SQL, data cleaning, business metrics, customer analysis and dashboard storytelling.

Business problem
Which customers generate the most value, which are becoming inactive, and which product combinations deserve a cross-selling experiment?

What you should build
Load transactions into PostgreSQL.
Create staging and cleaned analytical tables.
Handle cancellations, returns, missing customer IDs and invalid values.
Calculate Recency, Frequency and Monetary value.
Create understandable customer segments.
Calculate product-pair support, confidence and lift, including segment-level comparisons.
Build a Power BI dashboard and a short recommendation memo.
Suggested dashboard pages

Sales and customer overview.
Customer segments and revenue concentration.
Product combinations and cross-selling hypotheses.
What makes your version stand out
Reconcile dashboard totals with SQL.
Validate useful product relationships on a later time period.
Keep unidentified customers separate—do not combine all missing IDs into one “customer.”
Present estimated opportunities as assumptions, not achieved revenue gains.
Dataset and GitHub
Dataset: UCI Online Retail—contains invoice, product, quantity, price, timestamp and customer fields suitable for this project.⁠

⁠
Reference repo: Retail RFM, cohort and market-basket analysis—useful for PostgreSQL/Python structure and analytical ideas. Review its cleaning choices critically rather than copying them.⁠

⁠
Learning resources
PostgreSQL tutorial
Microsoft Power BI learning
mlxtend association rules
Final deliverables: SQL scripts, data dictionary, Power BI dashboard, cleaning report and business memo.

Project 2: A/B Experiment Analysis
Cookie Cats retention experiment + statistical decision memo

Why I recommend it: It demonstrates statistical judgment—a different skill from dashboarding—and is especially useful for product analyst roles.

Business problem
Should a mobile game move its first progression gate from level 30 to level 40?

What you should build
Check experiment assignment counts and data quality.
Define a primary outcome, such as day-7 retention.
Calculate absolute and relative treatment effects.
Report confidence intervals and an appropriate hypothesis test.
Add bootstrap uncertainty estimates.
Estimate sample size for a future experiment using a stated minimum detectable effect.
Optionally add a Bayesian comparison.
Write a ship / do not ship / gather more evidence memo.
What makes your version stand out
Explain practical importance, not just statistical significance.
Account for multiple comparisons if testing several outcomes.
Discuss what the dataset cannot establish.
Important: Do not define causal “casual versus hardcore” segments using sum_gamerounds. That field measures activity over the first 14 days, so it is post-treatment behavior and overlaps the retention outcomes.⁠

⁠

Dataset and GitHub
Reference repo and data dictionary: yufung/ab-testing-cookie-cats—frequentist and Bayesian analysis.⁠

⁠
Alternative notebook/data reference: Cookie Cats retention analysis
Learning resources
Statsmodels proportion tests
Statsmodels power analysis
SciPy bootstrap
Final deliverables: Reproducible notebook, experiment checks, uncertainty estimates and a one-page decision memo.

2. AI/ML
Project 1: Industrial Sensor-Fault Detection
Scania APS classification + cost-aware evaluation + inference API

Why I recommend it: It fits your sensor/IoT interests and demonstrates both ML fundamentals and software engineering.

Business problem
Can sensor measurements help identify APS-related truck failures while balancing missed failures against unnecessary inspections?

What you should build
Profile missing values and class imbalance.
Build preprocessing using a scikit-learn Pipeline.
Train a logistic-regression baseline.
Compare a tree-based model such as XGBoost or CatBoost.
Select the decision threshold using validation data and an explicit cost function.
Serve predictions through FastAPI.
Add Docker, schema validation and automated tests.
Evaluation
Precision, recall and PR-AUC.
Confusion matrix at the selected threshold.
Cost under the stated error-cost assumptions.
Inference latency.
The Scania dataset is highly imbalanced and includes a cost-oriented evaluation context, which makes it suitable for this approach.⁠

⁠

What makes your version stand out
Compare default threshold versus cost-selected threshold. Demonstrate batch replay through the API, but do not claim the dataset establishes real-time failure lead times.

Dataset and GitHub
Dataset: UCI Scania APS Failure
Reference repo: Shravan4598/Sensor-Fault-Detection—useful for modular ingestion, validation, training and prediction pipeline structure.⁠

⁠
Learning resources
Scikit-learn pipelines
Scikit-learn threshold tuning
FastAPI tutorial
Docker getting started
Final deliverables: Training pipeline, model comparison, cost analysis, containerized API and tests.

Project 2: Explainable Churn Prediction
Calibrated probabilities + SHAP + retention prioritization

Why I recommend it: It is easier to explain to business-facing interviewers and complements the industrial ML project.

Business problem
Given limited retention-team capacity, which customers should be reviewed first?

What you should build
Clean a public Telco Customer Churn dataset.
Create train/validation/test splits before fitting preprocessing.
Compare logistic regression with gradient boosting.
Evaluate probability calibration.
Add SHAP explanations.
Produce a ranked retention-review queue.
Expose batch scoring or an API.
Evaluation
ROC-AUC and PR-AUC.
Calibration/Brier score.
Precision and recall among the top-ranked customers.
Sensitivity to contact-budget and customer-value assumptions.
What makes your version stand out
Compare prioritization by:

Churn probability.
Customer value.
Churn probability × a clearly defined value proxy.
Do not call this “revenue saved.” Without intervention data, it is a prioritization simulation, not evidence that contacting a customer prevents churn.

GitHub and data
Reference repo: Princeadeola/churn-api—documents model comparisons, SHAP explanations, FastAPI and tests.⁠

⁠
Data reference: Telco Customer Churn dataset and example
Learning resources
Scikit-learn probability calibration
SHAP documentation
Scikit-learn common pitfalls
Final deliverables: Model card, calibration report, explanation examples and ranked customer-review output.

3. GenAI
Project 1: Evaluated Domain-Specific RAG
Hybrid retrieval + citations + abstention + security tests

Why I recommend it: It is your best broad GenAI project, provided evaluation is central rather than optional.

Business problem
Can users obtain reliable, verifiable answers from a bounded document collection?

For you, IoT manuals or a defined collection of technical papers would be a good domain because you can judge answer quality.

What you should build
Parse and version the documents.
Preserve page/section metadata.
Create a dense-retrieval baseline.
Compare hybrid BM25 + vector retrieval.
Generate answers with evidence citations.
Return “insufficient evidence” when appropriate.
Evaluate normal, unanswerable and adversarial questions.
Evaluation
Retrieval Recall@k.
Answer correctness and citation support.
Unanswerable-question handling.
Latency and cost per question.
Prompt-injection resistance on your own application.
GitHub
ronitgulia/RAG-Chatbot—documents FAISS/BM25 hybrid retrieval and RAGAS evaluation.⁠

⁠
Hybrid-versus-semantic RAG evaluation—useful for comparative evaluation structure.⁠

⁠
Learning resources
Sentence Transformers
RAGAS documentation
Promptfoo documentation
Your differentiator: A held-out benchmark and an ablation report—not a longer feature list. Manually review a sample of automated judge scores.

Final deliverables: Searchable corpus, demo, labelled benchmark, evaluation report and failure analysis.

Project 2: Invoice Extraction with Validated JSON
PDF → structured fields → validation → review queue

Why I recommend it: It has clearer outputs and easier evaluation than an open-ended chatbot.

Business problem
Can invoices be converted into structured records while detecting missing or inconsistent information?

What you should build
Start with text-based PDFs.
Extract vendor, invoice number, dates, currency, totals and line items.
Define the output contract with Pydantic.
Use deterministic parsing where appropriate and an LLM for difficult fields.
Validate arithmetic and required fields.
Route uncertain or inconsistent cases to human review.
Export validated records to CSV or a database.
Evaluation
Normalized field-level accuracy.
Line-item extraction precision/recall.
Complete-document correctness.
Validation-failure and review rates.
Cost and latency per document.
Dataset strategy
Create labelled synthetic invoices across several layouts, then add permission-cleared examples. Hold out entire templates or vendors to test generalization.

GitHub
alexhanganu/doc-intel—schema-first extraction with rules, local LLMs and Pydantic. Its documentation lists scanned-PDF OCR as a roadmap item, so do not assume it already solves scanned documents.⁠

⁠
Tobjoe/receipt-extract—another reference for schema validation and field-level evaluation.⁠

⁠
Learning resources
Pydantic documentation
pdfplumber
Tesseract OCR—an extension for scanned documents.
Final deliverables: Extraction API/UI, schema, labelled documents, evaluation script and review workflow.

4. AI Agents
Project 1: Customer Support Operations Agent
Ticket triage + order lookup + policy retrieval + human approval

Why I recommend it: It demonstrates meaningful tool use, state, permissions and escalation—not just conversational output.

Business problem
Can an assistant resolve routine support requests while escalating uncertain or sensitive cases?

What you should build
Use a mock store with synthetic customers, orders and policies.

Workflow:
Ticket → identify intent → authenticated order lookup → retrieve policy → propose resolution → approval when required → draft response.

Tools

get_order
search_policy
draft_response
request_refund_approval
escalate_ticket
Start with one orchestrator and structured tools. Add multiple agents only if a benchmark demonstrates a benefit.

Evaluation
End-to-end task success.
Correct policy application.
Correct escalation.
Cross-customer data-access attempts.
Actions attempted without approval.
Latency, cost and tool-call count.
GitHub
LangGraph customer-support example—pinned historical version
LangGraph repository
Version warning: The old examples directory is explicitly archival. Use the historical notebook for design ideas and current documentation for APIs.⁠

⁠

Learning resources
LangGraph overview
LangGraph interrupts
Building effective agents
Final deliverables: Agent demo, tool contracts, approval flow, traces and a scenario-based test suite.

Project 2: Read-Only Text-to-SQL Analytics Agent
Natural language → validated query → result → explanation

Why I recommend it: This is the strongest bridge between your DA and agent portfolios.

Business problem
Can a nontechnical user ask business questions and receive correct, traceable database answers?

What you should build
Use the PostgreSQL database from your retail project.

Retrieve relevant schema and metric definitions.
Generate SQL.
Validate the parsed query.
Execute using a restricted database role.
Return the table, SQL and explanation.
Add bounded error correction.
Ask for clarification when the question is ambiguous.
Evaluation
Build a held-out question set covering joins, aggregation, dates, rankings and ambiguous requests.

Measure:

Result correctness, not just executable SQL.
Correct clarification/refusal behavior.
Unsafe-query handling.
Latency and retry count.
GitHub
bhu1421/RAG-Based-Text-to-SQL-System—documents schema retrieval, PostgreSQL execution, validation and bounded correction ideas.⁠

⁠
LangGraph repository
Learning resources
Official custom SQL-agent tutorial
SQLGlot parser
PostgreSQL privileges
Critical safeguard: Keyword filtering is not enough. Use database-enforced permissions, allowlisted views, query validation, timeouts and resource limits. The official tutorial also warns that its demonstration tools are not production security controls.⁠

⁠

Final deliverables: Agent UI, read-only database configuration, benchmark questions, expected results and security tests.