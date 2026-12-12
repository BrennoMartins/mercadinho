# Mercadinho (backend do Aroma Sabor OS)

API REST em Java 23 / Spring Boot. Este documento descreve as **regras financeiras** implementadas e os contratos HTTP
relacionados. A implementação é a fonte de verdade; qualquer divergência deve ser tratada como defeito de uma das
partes, não resolvida silenciosamente.

Principais classes: `SaleService`, `SaleDiscountAllocator`, `SaleGrossProfitCalculator`, `SaleRepository`
(`getGrossProfitSummary`), `SalesReportService`, `DashboardService` e a migration
`V11__add_historical_sale_item_financial_data.sql`. O consumo no frontend está descrito no README de `aroma-sabor-web`.

## Identificadores de produtos

`barcode` representa o código de fábrica cadastrado para o produto e é opcional. Se informado, o valor é preservado
exatamente como recebido, inclusive zeros à esquerda; não é validado nem classificado como EAN/GTIN oficial.

Se o código de fábrica estiver ausente, o backend gera `internalCode` usando a sequência PostgreSQL
`product_internal_code_seq`, criada pela migration `V12__add_product_internal_code.sql`. O formato é `AS` seguido de
10 dígitos, por exemplo `AS0000000001`. O cliente não pode escolher esse valor. O identificador interno permanece
imutável em edições e reativações; códigos de fábrica existentes continuam sendo editáveis, mas não podem ser
removidos nem convertidos acidentalmente em códigos internos. Em atualizações, omitir `barcode` ou enviá-lo como
`null` mantém o identificador atual; uma string vazia não pode ser usada para removê-lo.

As respostas expõem `barcode` e `internalCode` separadamente. Produtos com código de fábrica têm `internalCode` nulo;
produtos sem ele recebem um código interno. O formato `AS` seguido de 10 dígitos é reservado aos códigos internos,
sem distinção de caixa: um código de fábrica nesse formato não pode colidir com um código interno. Códigos de
fábrica continuam sendo armazenados e consultados com sua grafia exata, inclusive quando diferem apenas na caixa.
O scanner e o catálogo reconhecem códigos internos em qualquer combinação de caixa do prefixo.

As tabelas `product_identifiers` e `product_reserved_identifier_claims`, mantidas por triggers, protegem essas regras
no PostgreSQL, inclusive contra gravações concorrentes. A sequência percorre os valores de 1 a 9999999999 e reinicia
em 1 ao chegar ao limite; códigos ocupados são ignorados. Se todo o espaço estiver ocupado, a criação retorna 409
sem persistir o produto. A V12 inicia a sequência sem utilizar códigos de fábrica legados; a V13 a posiciona após
o maior código interno existente, preservando todos os identificadores. A V13 interrompe a migração e informa os
produtos envolvidos se encontrar uma colisão anterior, sem decidir automaticamente como resolvê-la.
A V13 bloqueia gravações de produtos durante a atualização; planeje sua execução com as versões antigas da
aplicação interrompidas.

O banco verifica, no fim da transação, a correspondência entre os produtos, os identificadores e as reservas.
Alterações diretas que deixem essas tabelas divergentes são revertidas; o mesmo vale para alterações do identificador
ou do produto ao qual a reserva pertence. A V13 verifica a consistência dos registros anteriores antes de concluir.
As verificações não protegem contra um proprietário ou administrador que desative triggers, altere o esquema ou
execute `TRUNCATE` diretamente nas tabelas auxiliares. Essas operações exigem controle administrativo.

### Roles de migração e execução

A V14 preserva V12/V13 e limita as duas funções que sincronizam identificadores: elas são `SECURITY DEFINER`,
pertencem à role de migração, têm `search_path` fixo, referenciam as tabelas pelo schema e recusam triggers
vinculados a outras tabelas. A V14 revoga o acesso de execução dessas funções a `PUBLIC` e a outros destinatários
previamente autorizados. Os testes também cobrem triggers indevidos criados antes da V14.

Essa abordagem permite que a role de execução tenha apenas leitura nas tabelas auxiliares. Manter as funções como
`SECURITY INVOKER` exigiria conceder escrita direta nessas tabelas à aplicação; conceder somente leitura sem a V14
interromperia os cadastros e edições. Não conceda execução das funções privilegiadas a outras roles nem permita que
roles não confiáveis alterem as funções, triggers ou o schema da aplicação.

Em um banco dedicado, uma role de migração não administrativa e sem memberships deve ser proprietária do schema e
dos seus objetos V1–V14, executar o Flyway e manter DDL, funções e triggers. Em particular, não use superusuário
como proprietário das funções `SECURITY DEFINER`. Antes de migrar um banco existente, confirme os proprietários e os
privilégios efetivos: criar uma nova role não transfere automaticamente a propriedade dos objetos antigos. A role de execução
deve ser um login distinto, sem ownership, memberships, privilégios administrativos, `CREATE` ou `TEMPORARY` no
banco, `CREATE` em schemas, nem possibilidade de assumir a role de migração. Não reutilize essa role em outros bancos
sem avaliar seus privilégios neles.

Após V14, o roteiro **operacional separado** `src/main/resources/db/roles/grant_runtime.sql` concede:

| Objeto | Privilégios da role de execução |
| --- | --- |
| `categories` | `SELECT`, `INSERT`, `UPDATE`, `DELETE` |
| `products`, `turns` | `SELECT`, `INSERT`, `UPDATE` |
| `sales`, `sale_items`, `stock_movements` | `SELECT`, `INSERT` |
| `product_identifiers`, `product_reserved_identifier_claims` | `SELECT` |
| Sequências de IDs e `product_internal_code_seq` | `USAGE` |
| Schema e função de verificação de integridade | `USAGE` e `EXECUTE`, respectivamente |

O roteiro verifica a role de migração e o ownership do schema; revoga concessões diretas existentes nas tabelas
listadas, no histórico Flyway padrão e nas sequências antes de aplicar a lista; e confirma os acessos exigidos.
Ele rejeita ownership, membership, privilégios administrativos, DDL, `TRUNCATE` ou `TRIGGER` nas tabelas do banco,
escrita nas auxiliares e outras concessões excessivas verificadas mesmo quando vierem de `PUBLIC`. Ele não cria roles
nem remove concessões a `PUBLIC` ou de outras roles. Requer `CONNECT` já concedido e não configura privilégios para
funcionalidades futuras. Configurações Flyway que alterem o nome ou schema do histórico exigem revisão adicional.

Por exemplo, a partir da raiz do projeto, um operador autorizado pode usar `psql` conectado **como role proprietária
de migração**, com conexão configurada por um serviço local seguro, sem senha no comando:

```text
psql "service=<servico-configurado>" -v ON_ERROR_STOP=1 -v app_schema=<schema> -v runtime_role=<role-runtime>
BEGIN;
SET LOCAL search_path TO :"app_schema", pg_catalog;
SELECT set_config('aromasabor.runtime_role', :'runtime_role', true);
\i src/main/resources/db/roles/grant_runtime.sql
COMMIT;
```

O schema selecionado deve ser o schema real da aplicação. Em caso de erro, interrompa e revise o ambiente antes de
prosseguir. PostgreSQL pode conceder `TEMPORARY` no banco ou `CREATE` no schema `public` a `PUBLIC`; corrigir essas
concessões pode afetar outros usuários. Um administrador deve avaliar previamente seu impacto e preparar um banco
dedicado; o roteiro não altera essas concessões globais automaticamente. Revise também propriedades de funções,
privilégios efetivos, outras roles e alterações futuras de permissões.

Por padrão, a aplicação ainda habilita Flyway com o datasource configurado. Para manter credenciais de migração fora
do processo de execução, execute o Flyway em uma etapa separada e autorizada, usando as migrations do mesmo artefato,
e inicie a aplicação com `SPRING_FLYWAY_ENABLED=false` e `DB_USERNAME`/`DB_PASSWORD` da role de execução. Garanta que
todas as migrations tenham concluído antes de subir o serviço. Alternativamente, Spring aceita configuração Flyway
separada (`SPRING_FLYWAY_URL`, `SPRING_FLYWAY_USER`, `SPRING_FLYWAY_PASSWORD`), mas manter essas credenciais no
serviço concede ao processo acesso de migração e não oferece o mesmo isolamento. Nenhuma role, credencial ou
configuração de produção é criada automaticamente. Para um schema diferente do padrão da conexão, configure também
o schema da aplicação e do Flyway de forma consistente, por exemplo com `SPRING_DATASOURCE_HIKARI_SCHEMA` para o pool.

Novos códigos internos vão de `AS0000000001` a `AS9999999999`; `AS0000000000` não é gerado nem aceito em novas
gravações. Um eventual código interno zero preexistente é preservado em edições que não o substituam, e um código
de fábrica legado com esse valor permanece válido. O banco ordena os bloqueios de identificadores reservados em
cada alteração. Em caso de deadlock ou falha de serialização traduzida pelo Spring, a API de produtos responde
503; não há repetição automática da transação.

**Histórico Flyway:** conforme confirmado antes desta alteração, V12 e V13 ainda não foram aplicadas em ambiente
compartilhado; ambas podem ter checksums diferentes de versões de desenvolvimento anteriores. Para uma instalação
isolada que já tenha aplicado uma versão anterior, faça backup e verifique seu histórico Flyway e os checksums
das versões antigas contra uma cópia conhecida. Valide primeiro a atualização em uma cópia descartável, incluindo
a resolução manual de eventuais conflitos. Somente após confirmar que as divergências de checksum correspondem às correções intencionais,
um operador autorizado pode executar `repair` do Flyway para reconciliar o histórico e então aplicar a V13.
`repair` não corrige dados nem deve ser executado automaticamente ou para esconder outras divergências.

## Execução com Docker

Na raiz do backend, construa a imagem com `docker build -t mercadinho:local .`.
Execute com `docker run --rm --env-file /caminho/para/ambiente-local.env -p 8080:8080 mercadinho:local`.
O arquivo de ambiente deve fornecer `DB_URL` (URL JDBC acessível pelo container), `DB_USERNAME` e `DB_PASSWORD`.
A aplicação precisa de PostgreSQL disponível e executa as migrations Flyway na inicialização; utilize um banco
descartável para testes. Não inclua o arquivo de ambiente na imagem nem o versione.

O container usa a porta `PORT` ou 8080 por padrão. Para outra porta, forneça `-e PORT=10000` e ajuste o
mapeamento para `-p 10000:10000`. No Render, configure as variáveis no serviço e utilize o runtime Docker.

O container define `JAVA_TOOL_OPTIONS=-Xms64m -Xmx128m` como configuração inicial de heap. No Render, substitua
o valor completo dessa variável para ajustar os limites sem alterar a imagem. Verifique também `JDK_JAVA_OPTIONS`,
`_JAVA_OPTIONS` e o comando de inicialização para evitar opções conflitantes. A JVM registra o conteúdo de
`JAVA_TOOL_OPTIONS` na inicialização; nunca coloque segredos nessa variável ou em argumentos da JVM.

Para diagnóstico temporário, após verificar que nenhum argumento da JVM ou do comando contém dados sensíveis,
acrescente as opções abaixo ao valor de `JAVA_TOOL_OPTIONS` no Render:

```text
-Xms64m -Xmx128m -XX:+PrintCommandLineFlags -Xlog:os+container=trace -Xlog:arguments=info
```

Os logs mostram o heap reconhecido, informações disponíveis sobre os limites do container e os argumentos JVM
efetivos. O log de argumentos também pode incluir propriedades e argumentos da aplicação: não ative o diagnóstico
se contiverem segredos. Remova as três opções de diagnóstico após a análise. O heap não limita a memória total
do processo; monitore também o consumo do container e possíveis erros de falta de memória.

## Configuração de produção

Ative o perfil `prod` com `SPRING_PROFILES_ACTIVE=prod`. Configure as variáveis no serviço, sem versionar segredos:

| Variável | Obrigatória | Padrão | Finalidade / exemplo sem credenciais |
| --- | --- | --- | --- |
| `DB_URL` | Sim | Nenhum | URL JDBC, por exemplo `jdbc:postgresql://<host>:5432/<banco>?sslmode=require` |
| `DB_USERNAME` | Sim | Nenhum | Usuário do PostgreSQL, por exemplo `operador_app` |
| `DB_PASSWORD` | Sim | Nenhum | Senha fornecida como segredo, por exemplo `<segredo>` |
| `SPRING_PROFILES_ACTIVE` | Para produção | Nenhum | `prod` |
| `PORT` | Não | `8080` no container | Porta HTTP, por exemplo `10000`; o Render a fornece |
| `TZ` | Não | Fuso padrão da JVM | Consulte a decisão de timezone abaixo antes de usar `America/Sao_Paulo` |
| `CORS_ALLOWED_ORIGINS` | Para frontend de outra origem | Vazio em `prod` | Lista separada por vírgula, por exemplo `https://frontend.example.com` |
| `DB_POOL_MAX_SIZE` | Não | `5` em `prod` | Máximo de conexões por instância, por exemplo `5` |
| `DB_POOL_MIN_IDLE` | Não | `0` em `prod` | Mínimo de conexões ociosas, por exemplo `0` |
| `DB_POOL_CONNECTION_TIMEOUT_MS` | Não | `2000` em `prod` | Espera máxima por conexão do pool em milissegundos, por exemplo `2000` |

O CORS aceita origens HTTP/HTTPS exatas, sem wildcard ou credenciais, para os métodos GET, POST, PUT e DELETE
e cabeçalhos `Content-Type` e `Accept`. Fora de `prod`, as origens locais `http://localhost:5173` e
`http://127.0.0.1:5173` são o padrão e `Origin: null` continua permitido somente na consulta por código de
barras. Em `prod`, configure explicitamente as origens necessárias; `Origin: null` não é permitido por padrão.
CORS não substitui autenticação ou autorização.

O Actuator expõe somente saúde, sem detalhes: `/actuator/health/liveness` verifica a aplicação e
`/actuator/health/readiness` também verifica o banco. Recomenda-se configurar este último como health check HTTP
do Render. Uma indisponibilidade compartilhada do banco pode levar o Render a reiniciar instâncias; monitore esse
comportamento. O limite de espera do pool não limita todas as operações de rede: avalie `connectTimeout` e
`socketTimeout` do JDBC para respeitar o prazo de health check. `idleTimeout` e `maxLifetime` permanecem nos
padrões do Hikari; dimensione o pool considerando todas as instâncias e conexões administrativas.
OpenAPI e Swagger UI ficam desativados no perfil `prod`.

### Timezone

Não é fixado um novo timezone nesta configuração. O horário operacional desejado é `America/Sao_Paulo`, mas
as datas históricas usam `TIMESTAMP` sem fuso; serviços usam o fuso padrão da JVM e o trigger usa o fuso da
sessão PostgreSQL. Antes de configurar `TZ` ou migrar dados, identifique o fuso usado para gravar o histórico,
alinhe JVM e sessões do banco e teste vendas, virada do dia, turnos e relatórios em banco descartável. Alterar
o fuso sem essa análise pode deslocar datas operacionais; não reinterprete dados históricos automaticamente.

## 1. Dados históricos dos itens vendidos

### Regra de negócio

No momento da venda, cada item (`sale_items`) grava os valores vigentes naquele instante:

| Dado | Coluna | Origem na criação |
| --- | --- | --- |
| Preço unitário | `unit_price` | Preço negociado enviado no item ou, se omitido, preço atual do produto |
| Custo unitário | `unit_cost_price` | Custo atual do produto |
| Nome do produto | `product_name_snapshot` | Nome atual do produto |
| Categoria | `category_id_snapshot`, `category_name_snapshot` | Categoria atual do produto (ambos `null` se não houver categoria) |
| Subtotal do item | `subtotal` | `unitPrice × quantity` |
| Desconto alocado | `discount_allocated_amount` | Rateio do desconto da venda (seção 3) |

A venda grava `subtotal`, `discount_amount` e `total`.

As respostas de leitura (`GET /sales`, `GET /sales/{id}`) devolvem **os valores gravados**
(`SaleService.toItemResponse`). Eles **não** devem ser reconstruídos consultando o cadastro atual: preço, custo, nome e
categoria do produto podem mudar depois, e recalcular a partir do cadastro alteraria faturamento, lucro e relatórios de
vendas já concluídas.

### Registros legados

A V11 adiciona as colunas de snapshot e `discount_allocated_amount` como **anuláveis e sem backfill**; a V8 já havia
adicionado `unit_cost_price` anulável; a V9 definiu, para vendas antigas, `subtotal = total` e `discount_amount = 0`.
Consequências:

- Itens legados mantêm `productName`, `categoryId`, `categoryName`, `unitCostPrice` e/ou `discountAllocatedAmount`
  como `null`. O backend não os preenche.
- `categoryId`/`categoryName` `null` também ocorre em vendas novas de produtos sem categoria; o campo sozinho não
  distingue os dois casos.
- A V11 também amplia `sales.subtotal`, `sales.total` e `sale_items.subtotal` para `NUMERIC(30,2)` e impõe:
  snapshots de categoria em par (ambos nulos ou ambos preenchidos) e
  `0 <= discount_allocated_amount <= subtotal` do item.

## 2. Custo do produto

- **Obrigatório em novas vendas.** Se `product.costPrice` for `null`, a criação falha com
  `ProductCostNotDefinedException` (HTTP `409`), e nada é persistido (a operação é transacional).
- **Zero é um custo válido** (produto de custo nulo, p.ex. brinde) e é diferente de custo ausente. Custo negativo é
  inválido; o custo aceita até 8 dígitos inteiros e 2 decimais. O banco também impõe `unit_cost_price >= 0`.
- **Custo ausente (`null`) só existe em dados legados.** Ele significa "custo histórico não registrado", e não zero:
  o item é contado em `itemsWithoutHistoricalCost` e seu lucro não é inventado.
- **Preservação:** o custo é copiado do produto para `sale_items.unit_cost_price` na criação. Alterar depois o custo
  do produto não afeta vendas já registradas.
- O cliente **não** envia custo; apenas o backend o define.

## 3. Descontos e rateio

### Conceitos

- **Desconto da venda** (`discountAmount`): valor geral em reais informado na criação (opcional, assume `0.00`).
  Não pode ser negativo, ter mais de 2 casas decimais nem mais de 8 dígitos inteiros, e não pode superar o subtotal
  (`400`).
- **Desconto alocado do item** (`discountAllocatedAmount`): parcela do desconto da venda atribuída a cada item.
- `total = subtotal − discountAmount`.

### Algoritmo (`SaleDiscountAllocator`)

1. Valores convertidos para **centavos inteiros** (`BigInteger`), sem ponto flutuante.
2. Cota proporcional de cada item: `piso(descontoCentavos × subtotalItemCentavos / subtotalVendaCentavos)`.
3. Os centavos restantes (`desconto − soma das cotas`) são distribuídos **um a um** pelo método do **maior resto**:
   os itens são ordenados pelo resto da divisão (decrescente).
4. **Desempate** pela ordem original dos itens na requisição (menor índice primeiro).
5. Garantias: a soma dos descontos alocados é exatamente o desconto da venda, e nenhum item recebe mais que seu
   subtotal (o algoritmo lança `IllegalArgumentException` se isso fosse violado). Subtotal total zero resulta em
   alocação zero para todos.

O banco valida apenas `0 <= alocado <= subtotal` por item; a igualdade entre soma e desconto total é garantida pelo
alocador na criação.

### Exemplos

Desconto `10.00` em três itens de `10.00`: cota de cada um = 3,33 com resto igual; sobra 1 centavo, e o empate vai ao
primeiro item → `3.34 / 3.33 / 3.33`.

Desconto `5.00` em itens de `10.00` e `20.00`: cotas `1.66` (resto 2000) e `3.33` (resto 1000); sobra 1 centavo, que
vai ao maior resto (primeiro item) → `1.67 / 3.33` (soma `5.00`).

## 4. Cálculo do lucro bruto

Três conceitos distintos nunca devem ser confundidos:

- **Lucro total conhecido:** todos os itens têm custo; o valor é o lucro da venda.
- **Contribuição conhecida:** apenas parte dos itens tem custo; o valor soma só esses itens. **Não é o lucro da
  venda.**
- **Indeterminado:** `grossProfitKnownAmount = null`; não há como calcular com segurança.

`grossProfitComplete` é `true` se, e somente se, `itemsWithoutHistoricalCost == 0`. Por isso, `null` sempre vem com
`grossProfitComplete = false`.

Lucro do item conhecido = `(unitPrice − unitCostPrice) × quantity`. O valor pode ser negativo.

| Cenário (venda `COMPLETED`) | `grossProfitKnownAmount` | `grossProfitComplete` |
| --- | --- | --- |
| Todos os custos conhecidos, com alocação em todos os itens e desconto > 0 | Σ lucro dos itens − Σ descontos alocados | `true` |
| Todos os custos conhecidos, alocação ausente em algum item (legado) | Σ lucro dos itens − desconto total da venda | `true` |
| Todos os custos conhecidos, sem desconto | Σ lucro dos itens | `true` |
| Todos os custos conhecidos e lucro exatamente zero | `0.00` (valor conhecido, não `null`) | `true` |
| Parte dos custos ausente, desconto `0` | Σ lucro dos itens com custo (contribuição conhecida) | `false` |
| Parte dos custos ausente, desconto > 0 e todo item **com custo** tem alocação | Σ lucro dos itens com custo − Σ descontos alocados a esses itens (contribuição conhecida) | `false` |
| Parte dos custos ausente, desconto > 0 e algum item **com custo** sem alocação (legado) | `null` | `false` |

Notas:

- **Desconto zero com custos ausentes:** como não há desconto a distribuir, a falta de alocação não impede o cálculo;
  o resultado é a contribuição conhecida, e não `null`.
- **Vendas legadas sem rateio:** se o desconto é maior que zero e há custo ausente, não é possível saber quanto do
  desconto pertence aos itens com custo, então o resultado é indeterminado (`null`). Se todos os custos são
  conhecidos, o desconto inteiro é subtraído e o lucro é total.
- **Exemplo (lucro parcial):** item A `10.00` com custo `4.00` (lucro 6,00) e item B `20.00` sem custo; desconto
  `3.00` alocado `1.00` a A e `2.00` a B. Contribuição conhecida = `6.00 − 1.00 = 5.00`, com
  `grossProfitComplete = false` e `itemsWithoutHistoricalCost = 1`. O lucro real da venda é desconhecido.
- **Exemplo (indeterminado):** mesma venda, mas legada, com desconto `3.00` e sem alocação em A →
  `grossProfitKnownAmount = null`.
- **Exemplo (zero conhecido):** item vendido a `4.00` com custo `4.00` → `0.00` / `true`.
- **Vendas não concluídas** (`status != COMPLETED`): a resposta devolve `grossProfitKnownAmount = null`,
  `grossProfitComplete = false` e `itemsWithoutHistoricalCost = 0`. Aqui `null` significa "não aplicável", não
  "indeterminado"; relatórios e dashboard ignoram essas vendas.

A lógica existe em duas implementações equivalentes: `SaleGrossProfitCalculator` (Java, por venda) e a consulta SQL
`SaleRepository.getGrossProfitSummary` (agregada). Qualquer alteração deve ser feita nas duas.

## 5. Contratos HTTP

### Requisição (`POST /sales`)

`items[]` (`productId`, `quantity`, `unitPrice` opcional) e `discountAmount` opcional. Não há campo de custo,
turno, subtotal ou desconto por item.

### Campos financeiros das respostas

| Campo | Onde | Significado |
| --- | --- | --- |
| `subtotal` | venda | Soma dos subtotais dos itens, antes do desconto |
| `discountAmount` | venda | Desconto total aplicado à venda |
| `total` | venda | `subtotal − discountAmount`; base do faturamento |
| `unitCostPrice` | item | Custo unitário gravado na venda; `null` = não registrado (legado); `0` = custo zero |
| `discountAllocatedAmount` | item | Parcela do desconto atribuída ao item; `0.00` = item sem desconto; `null` = rateio não registrado (legado) |
| `grossProfitKnownAmount` | venda, relatório, dashboard | Lucro bruto conhecido (seção 4); `null` = indeterminado; `0` = lucro conhecido igual a zero |
| `grossProfitComplete` | venda, relatório, dashboard | `true` se nenhum item concluído está sem custo histórico |
| `itemsWithoutHistoricalCost` | venda, relatório, dashboard | Quantidade de **itens** (não unidades) sem custo histórico |

Zero, `null` e ausência têm significados diferentes: **zero é um valor real**; **`null` é informação desconhecida
ou não aplicável**; um campo **ausente** não faz parte do JSON.

O backend atual sempre envia `subtotal` e `discountAmount` da venda e todos os campos de item acima (com `null`
quando legado). A tolerância a campos ausentes de versões anteriores da API é uma característica do **consumidor**
(ver README do frontend) e vale apenas para os campos ali listados.

## 6. Relatórios e dashboard

### Agregação

`GET /reports/sales?startDate&endDate` (período inclusivo) e `GET /dashboard/summary` (dia atual, fuso do sistema)
consideram somente vendas `COMPLETED`:

- `totalRevenue` / `revenue` = Σ `total`; `salesCount` = quantidade de vendas;
  `averageTicket` = faturamento ÷ vendas, arredondado a 2 casas (`HALF_UP`), `0.00` sem vendas.
- `grossProfitKnownAmount` = Σ do valor conhecido **de cada venda** (inclusive contribuições parciais), calculado no
  banco. Se **qualquer** venda do período for indeterminada, o agregado inteiro é `null`: não se soma uma parte do
  período como se fosse o todo.
- `itemsWithoutHistoricalCost` = Σ dos itens sem custo; `grossProfitComplete` = esse total é zero.
- Período/dia sem vendas: `0.00` e `grossProfitComplete = true`.

Combinações possíveis no agregado: valor + `true` (lucro total conhecido, incluindo `0`); valor + `false`
(contribuição conhecida — **não** é o lucro do período); `null` + `false` (indeterminado). `null` + `true` não ocorre.

A série `dailySales` do relatório contém apenas `date`, `revenue` e `salesCount` (todos os dias do período, em ordem,
com zeros nos dias sem venda); não traz lucro.

### Consistência transacional

`SalesReportService.getReport` e `DashboardService.getSummary` usam
`@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)`, de modo que as consultas de cada
chamada (faturamento, lucro, vendas recentes, turno atual no dashboard) enxergam o mesmo snapshot. Uma venda
confirmada entre duas dessas consultas não deixa o resumo incoerente (coberto por `DashboardConsistencyIT`, que
executa o serviço sem transação externa).

Limitações:

- O nível de isolamento só é aplicado quando o método **inicia** a transação. Se for chamado dentro de uma transação
  já existente, o Spring a reutiliza (propagação `REQUIRED` padrão) e o isolamento declarado é ignorado. O projeto
  não habilita `validateExistingTransaction`, e não há teste para esse cenário; hoje os controllers chamam os
  serviços diretamente, sem transação externa.
- O snapshot vale por chamada. `/dashboard/top-products` e `/dashboard/low-stock`
  (`DashboardInsightsService`, `@Transactional(readOnly = true)` sem isolamento explícito) e `GET /sales` são
  requisições e transações separadas e podem refletir momentos diferentes do resumo.
