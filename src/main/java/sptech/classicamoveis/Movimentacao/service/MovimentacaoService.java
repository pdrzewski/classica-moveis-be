package sptech.classicamoveis.Movimentacao.service;

import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.transaction.annotation.Transactional;
import sptech.classicamoveis.Colaborador.repository.ColaboradorRepository;
import sptech.classicamoveis.Cliente.repository.ClienteRepository;
import sptech.classicamoveis.Estabelecimento.repository.EstabelecimentoRepository;
import sptech.classicamoveis.Fornecedor.repository.FornecedorRepository;
import sptech.classicamoveis.Movimentacao.Movimentacao;
import sptech.classicamoveis.Movimentacao.ItemMovimentacao.ItemMovimentacao;
import sptech.classicamoveis.Movimentacao.ItemMovimentacao.ItemMovimentacaoRepository;
import sptech.classicamoveis.Movimentacao.ItemMovimentacao.dto.ItemMovimentacaoRequestDto;
import sptech.classicamoveis.Movimentacao.Pagamento.FormaPagamento.FormaPagamento;
import sptech.classicamoveis.Movimentacao.Pagamento.Pagamento;
import sptech.classicamoveis.Movimentacao.Pagamento.dto.PagamentoRequestDto;
import sptech.classicamoveis.Movimentacao.TipoMovimentacao.TipoMovimentacao;
import sptech.classicamoveis.Movimentacao.StatusMovimentacao.StatusMovimentacao;
import sptech.classicamoveis.Movimentacao.dto.MovimentacaoRequestDto;
import sptech.classicamoveis.Movimentacao.dto.MovimentacaoResponseDto;
import sptech.classicamoveis.Movimentacao.mapper.MovimentacaoMapper;
import sptech.classicamoveis.Movimentacao.MovimentacaoRepository;
import sptech.classicamoveis.Produto.repository.ProdutoRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Transactional
public class MovimentacaoService {

    private final MovimentacaoRepository movimentacaoRepository;
    private final ItemMovimentacaoRepository itemRepository;
    private final MovimentacaoMapper mapper;
    private final ColaboradorRepository colaboradorRepository;
    private final ClienteRepository clienteRepository;
    private final EstabelecimentoRepository estabelecimentoRepository;
    private final FornecedorRepository fornecedorRepository;
    private final ProdutoRepository produtoRepository;
    private final EstoqueService estoqueService;
    private final ProdutoEstoqueAlertaPublisher produtoEstoqueAlertaPublisher;
    private final MovimentacaoS3Service movimentacaoS3Service;

    @Transactional(readOnly = true)
    public MovimentacaoResponseDto buscarPorId(Integer id) {
        Movimentacao mov = movimentacaoRepository.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("Movimentação não encontrada com id: " + id));

        MovimentacaoResponseDto dto = mapper.toResponseDTO(mov);
        List<ItemMovimentacao> itens = itemRepository.findByMovimentacaoId(id);
        dto.setItens(mapper.toItemResponseDTOList(itens));

        return dto;
    }

    @Transactional(readOnly = true)
    public List<MovimentacaoResponseDto> listarVendasPendentes(Integer estabelecimentoId) {
        List<Movimentacao> vendas = movimentacaoRepository.findByTipoMovimentacaoAndStatus(
                TipoMovimentacao.VENDA,
                StatusMovimentacao.PENDENTE
        );

        List<Movimentacao> vendasFiltradas = new java.util.ArrayList<>();
        if (estabelecimentoId != null) {
            for (Movimentacao venda : vendas) {
                if (venda.getEstabelecimentoOrigem() != null &&
                        venda.getEstabelecimentoOrigem().getId().equals(estabelecimentoId)) {
                    vendasFiltradas.add(venda);
                }
            }
        } else {
            vendasFiltradas.addAll(vendas);
        }

        List<MovimentacaoResponseDto> dtoList = new java.util.ArrayList<>();
        for (Movimentacao mov : vendasFiltradas) {
            MovimentacaoResponseDto dto = mapper.toResponseDTO(mov);
            List<ItemMovimentacao> itens = itemRepository.findByMovimentacaoId(mov.getId());
            dto.setItens(mapper.toItemResponseDTOList(itens));
            dtoList.add(dto);
        }
        return dtoList;
    }

    @CacheEvict(cacheNames = "estoque-produtos", allEntries = true)
    public MovimentacaoResponseDto criar(MovimentacaoRequestDto requestDto) {
        validarMovimentacao(requestDto);

        Movimentacao mov = new Movimentacao();
        mov.setDataHora(LocalDateTime.now());
        mov.setTipoMovimentacao(requestDto.getTipoMovimentacao());
        mov.setObservacao(requestDto.getObservacao());

        // Definir status inicial conforme tipo
        mov.setStatus(definirStatusInicial(requestDto.getTipoMovimentacao()));

        // Carregar referências
        mov.setColaborador(colaboradorRepository.findById(requestDto.getColaboradorId())
                .orElseThrow(() -> new EntityNotFoundException("Colaborador não encontrado")));

        if (requestDto.getEstabelecimentoOrigemId() != null) {
            mov.setEstabelecimentoOrigem(estabelecimentoRepository.findById(requestDto.getEstabelecimentoOrigemId())
                    .orElseThrow(() -> new EntityNotFoundException("Estabelecimento origem não encontrado")));
        }

        if (requestDto.getEstabelecimentoDestinoId() != null) {
            mov.setEstabelecimentoDestino(estabelecimentoRepository.findById(requestDto.getEstabelecimentoDestinoId())
                    .orElseThrow(() -> new EntityNotFoundException("Estabelecimento destino não encontrado")));
        }

        if (requestDto.getClienteId() != null) {
            mov.setCliente(clienteRepository.findById(requestDto.getClienteId())
                    .orElseThrow(() -> new EntityNotFoundException("Cliente não encontrado")));
        }

        if (requestDto.getFornecedorId() != null) {
            mov.setFornecedor(fornecedorRepository.findById((long) requestDto.getFornecedorId())
                    .orElseThrow(() -> new EntityNotFoundException("Fornecedor não encontrado")));
        }

        // Calcular valor total
        double valorProdutos = requestDto.getItens().stream()
                .mapToDouble(ItemMovimentacaoRequestDto::getSubtotal)
                .sum();

        double frete = requestDto.getFrete() != null
                ? requestDto.getFrete()
                : 0.0;

        mov.setFrete(frete);

        double valorTotal = valorProdutos + frete;

        mov.setValorTotal(valorTotal);

        if (requestDto.getPagamentos() != null) {

            for (PagamentoRequestDto pagamentoDto : requestDto.getPagamentos()) {

                Pagamento pagamento = new Pagamento();

                pagamento.setFormaPagamento(
                        pagamentoDto.getFormaPagamento()
                );

                pagamento.setValor(
                        pagamentoDto.getValor()
                );

                pagamento.setQuantidadeParcelas(
                        pagamentoDto.getQuantidadeParcelas()
                );

                pagamento.setMovimentacao(mov);

                mov.getPagamentos().add(pagamento);
            }
        }

        Movimentacao saved = movimentacaoRepository.save(mov);

        // Criar itens
        for (ItemMovimentacaoRequestDto itemDto : requestDto.getItens()) {
            ItemMovimentacao item = new ItemMovimentacao();
            item.setMovimentacao(saved);
            item.setProduto(produtoRepository.findById(itemDto.getProdutoId())
                    .orElseThrow(() -> new EntityNotFoundException("Produto não encontrado")));
            item.setQtd(itemDto.getQuantidade());
            item.setPrecoUnitario(itemDto.getValorUnitario());
            item.setDesconto(itemDto.getDesconto());
            itemRepository.save(item);
        }

        MovimentacaoResponseDto dto = mapper.toResponseDTO(saved);
        List<ItemMovimentacao> itens = itemRepository.findByMovimentacaoId(saved.getId());
        dto.setItens(mapper.toItemResponseDTOList(itens));

        if (movimentacaoS3Service != null) {
            movimentacaoS3Service.enviarMovimentacaoJson(saved.getId(), requestDto);
        }

        // Disparar alerta de estoque mínimo (publicado após o commit da transação)
        if (produtoEstoqueAlertaPublisher != null) {
            produtoEstoqueAlertaPublisher.publishAlertaEstoqueMinimo(saved, itens);
        }

        return dto;
    }

    @CacheEvict(cacheNames = "estoque-produtos", allEntries = true)
    public MovimentacaoResponseDto concluir(Integer id) {

        Movimentacao mov = movimentacaoRepository.findById(id)
                .orElseThrow(() ->
                        new EntityNotFoundException(
                                "Movimentação não encontrada"
                        )
                );

        if (!mov.getTipoMovimentacao().equals(TipoMovimentacao.VENDA)) {
            throw new IllegalArgumentException(
                    "Apenas vendas pendentes podem ser concluídas"
            );
        }

        if (!mov.getStatus().equals(StatusMovimentacao.PENDENTE)) {
            throw new IllegalArgumentException(
                    "Apenas movimentações pendentes podem ser concluídas"
            );
        }

        List<ItemMovimentacao> itens =
                itemRepository.findByMovimentacaoId(id);

        mov.setStatus(StatusMovimentacao.CONCLUIDO);
        mov.setDataHoraEntrega(LocalDateTime.now());

        Movimentacao saved = movimentacaoRepository.save(mov);

        MovimentacaoResponseDto dto = mapper.toResponseDTO(saved);

        dto.setItens(mapper.toItemResponseDTOList(itens));

        return dto;
    }

    @CacheEvict(cacheNames = "estoque-produtos", allEntries = true)
    public MovimentacaoResponseDto cancelar(Integer id) {
        Movimentacao mov = movimentacaoRepository.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("Movimentação não encontrada"));

        if (!mov.getStatus().equals(StatusMovimentacao.PENDENTE)) {
            throw new IllegalArgumentException("Apenas movimentações pendentes podem ser canceladas");
        }

        mov.setStatus(StatusMovimentacao.CANCELADO);
        Movimentacao saved = movimentacaoRepository.save(mov);

        MovimentacaoResponseDto dto = mapper.toResponseDTO(saved);
        List<ItemMovimentacao> itens = itemRepository.findByMovimentacaoId(saved.getId());
        dto.setItens(mapper.toItemResponseDTOList(itens));

        return dto;
    }

    public MovimentacaoResponseDto ocultar(Integer id) {

        Movimentacao mov = movimentacaoRepository.findById(id)
                .orElseThrow(() ->
                        new EntityNotFoundException(
                                "Movimentação não encontrada"
                        )
                );

        if (mov.getStatus() == StatusMovimentacao.PENDENTE) {
            throw new IllegalArgumentException(
                    "Não é possível ocultar uma venda pendente"
            );
        }

        mov.setVisivel(false);

        Movimentacao saved = movimentacaoRepository.save(mov);

        MovimentacaoResponseDto dto = mapper.toResponseDTO(saved);

        List<ItemMovimentacao> itens =
                itemRepository.findByMovimentacaoId(saved.getId());

        dto.setItens(mapper.toItemResponseDTOList(itens));

        return dto;
    }

    private StatusMovimentacao definirStatusInicial(TipoMovimentacao tipo) {
        return switch (tipo) {
            case VENDA -> StatusMovimentacao.PENDENTE;
            case COMPRA, TRANSFERENCIA, AJUSTE_ENTRADA, AJUSTE_SAIDA, DEVOLUÇÃO -> StatusMovimentacao.CONCLUIDO;
            default -> StatusMovimentacao.PENDENTE;
        };
    }

    private void validarMovimentacao(MovimentacaoRequestDto dto) {
        if (dto == null || dto.getTipoMovimentacao() == null) {
            throw new IllegalArgumentException("O tipo da movimentação é obrigatório.");
        }
        if (dto.getItens() == null || dto.getItens().isEmpty()) {
            throw new IllegalArgumentException("A movimentação deve conter pelo menos um item");
        }

        for (ItemMovimentacaoRequestDto item : dto.getItens()) {
            if (item.getProdutoId() == null) {
                throw new IllegalArgumentException("Produto é obrigatório em todos os itens");
            }

            if (item.getQuantidade() == null || item.getQuantidade() <= 0) {
                throw new IllegalArgumentException("A quantidade de cada item deve ser maior que zero");
            }
            if (item.getValorUnitario() == null || item.getValorUnitario() < 0) {
                throw new IllegalArgumentException("O valor unitário deve ser informado e não pode ser negativo.");
            }
            if (item.getDesconto() != null && item.getDesconto() < 0) {
                throw new IllegalArgumentException("O desconto não pode ser negativo.");
            }
            if (item.getDesconto() != null && item.getDesconto() > item.getQuantidade() * item.getValorUnitario()) {
                throw new IllegalArgumentException("O desconto não pode ser maior que o valor do item.");
            }
        }

        switch (dto.getTipoMovimentacao()) {
            case VENDA -> validarVenda(dto);
            case COMPRA -> validarCompra(dto);
            case TRANSFERENCIA -> validarTransferencia(dto);
            case AJUSTE_ENTRADA, AJUSTE_SAIDA, DEVOLUÇÃO -> validarAjuste(dto);
        }
    }

    private void validarVenda(MovimentacaoRequestDto dto) {

            if (dto.getEstabelecimentoOrigemId() == null ||
                    dto.getClienteId() == null ||
                    dto.getColaboradorId() == null) {

                throw new IllegalArgumentException(
                        "Venda deve ter: estabelecimento origem, cliente e colaborador"
                );
            }

            if (dto.getPagamentos() == null ||
                    dto.getPagamentos().isEmpty()) {

                throw new IllegalArgumentException(
                        "A venda deve possuir pelo menos um pagamento"
                );
            }

        if (dto.getFrete() == null) {
            throw new IllegalArgumentException(
                    "O frete é obrigatório para vendas"
            );
        }

        if (dto.getFrete() < 0) {
            throw new IllegalArgumentException(
                    "O frete não pode ser negativo"
            );
        }

        double valorTotalVenda = 0.0;

        for (ItemMovimentacaoRequestDto item : dto.getItens()) {
            valorTotalVenda += item.getSubtotal();
        }

        double frete = dto.getFrete() != null
                ? dto.getFrete()
                : 0.0;

        if (frete < 0) {
            throw new IllegalArgumentException(
                    "O frete não pode ser negativo"
            );
        }

        valorTotalVenda += frete;

            double valorTotalPagamentos = 0.0;

        for (PagamentoRequestDto pagamento : dto.getPagamentos()) {

            if (pagamento.getFormaPagamento() == null) {

                throw new IllegalArgumentException(
                        "A forma de pagamento é obrigatória"
                );
            }

            if (pagamento.getValor() == null ||
                    pagamento.getValor() <= 0) {

                throw new IllegalArgumentException(
                        "O valor do pagamento deve ser maior que zero"
                );
            }

            // Se não informar parcelas, será considerado 1
            if (pagamento.getQuantidadeParcelas() == null) {
                pagamento.setQuantidadeParcelas(1);
            }

            if (pagamento.getQuantidadeParcelas() <= 0) {

                throw new IllegalArgumentException(
                        "A quantidade de parcelas deve ser maior que zero"
                );
            }

            // Apenas cartão de crédito pode ter mais de uma parcela
            if (pagamento.getFormaPagamento() != FormaPagamento.CARTAO_CREDITO
                    && pagamento.getQuantidadeParcelas() > 1) {

                throw new IllegalArgumentException(
                        "Apenas o cartão de crédito pode ter mais de uma parcela"
                );
            }

            valorTotalPagamentos += pagamento.getValor();
        }

            /*
             * Verifica se a soma dos pagamentos
             * é igual ao valor da venda.
             */
            if (Math.abs(
                    valorTotalVenda - valorTotalPagamentos
            ) > 0.01) {

                throw new IllegalArgumentException(
                        "A soma dos pagamentos deve ser igual ao valor total da venda. "
                                + "Valor da venda: R$ "
                                + String.format("%.2f", valorTotalVenda)
                                + ". Valor pago: R$ "
                                + String.format("%.2f", valorTotalPagamentos)
                );
            }

            if (dto.getEstabelecimentoDestinoId() != null ||
                    dto.getFornecedorId() != null) {

                throw new IllegalArgumentException(
                        "Venda não pode ter estabelecimento destino ou fornecedor"
                );
            }

        validarEstoqueVenda(dto);
    }

    private void validarCompra(MovimentacaoRequestDto dto) {
        if (dto.getEstabelecimentoDestinoId() == null || dto.getFornecedorId() == null ||
                dto.getColaboradorId() == null ) {
            throw new IllegalArgumentException("Compra deve ter: estabelecimento destino, fornecedor, colaborador e forma de pagamento");
        }

        if (dto.getEstabelecimentoOrigemId() != null || dto.getClienteId() != null) {
            throw new IllegalArgumentException("Compra não pode ter estabelecimento origem ou cliente");
        }

        if (dto.getPagamentos() != null && !dto.getPagamentos().isEmpty()) {
            throw new IllegalArgumentException("Compra não pode ter forma de pagamento");
        }
    }

    private void validarTransferencia(MovimentacaoRequestDto dto) {

        if (dto.getEstabelecimentoOrigemId() == null ||
                dto.getEstabelecimentoDestinoId() == null ||
                dto.getColaboradorId() == null) {

            throw new IllegalArgumentException(
                    "Transferência deve ter: estabelecimento origem, destino e colaborador"
            );
        }

        if (dto.getEstabelecimentoOrigemId()
                .equals(dto.getEstabelecimentoDestinoId())) {

            throw new IllegalArgumentException(
                    "Origem e destino devem ser estabelecimentos diferentes"
            );
        }

        if (dto.getClienteId() != null ||
                dto.getFornecedorId() != null ||
                (dto.getPagamentos() != null && !dto.getPagamentos().isEmpty())) {

            throw new IllegalArgumentException(
                    "Transferência não pode ter cliente, fornecedor ou forma de pagamento"
            );
        }

        validarEstoqueTransferencia(dto);
    }

    private void validarAjuste(MovimentacaoRequestDto dto) {
        if (dto.getEstabelecimentoOrigemId() == null || dto.getColaboradorId() == null ||
                dto.getObservacao() == null || dto.getObservacao().isEmpty()) {
            throw new IllegalArgumentException("Ajuste deve ter: estabelecimento origem, colaborador e observação");
        }

        if (dto.getEstabelecimentoDestinoId() != null || dto.getClienteId() != null ||
                dto.getFornecedorId() != null ||
                (dto.getPagamentos() != null && !dto.getPagamentos().isEmpty())) {
            throw new IllegalArgumentException("Ajuste não pode ter estabelecimento destino, cliente, fornecedor ou forma de pagamento");
        }

        if (dto.getTipoMovimentacao() == TipoMovimentacao.AJUSTE_SAIDA) {
            validarEstoqueAjusteSaida(dto);
        }
    }

    private void validarEstoqueAjusteSaida(MovimentacaoRequestDto dto) {
        Map<Integer, Integer> quantidadePorProduto = new HashMap<>();

        for (ItemMovimentacaoRequestDto item : dto.getItens()) {
            quantidadePorProduto.put(
                    item.getProdutoId(),
                    quantidadePorProduto.getOrDefault(item.getProdutoId(), 0)
                            + item.getQuantidade()
            );
        }

        for (Map.Entry<Integer, Integer> entrada : quantidadePorProduto.entrySet()) {
            Integer produtoId = entrada.getKey();
            Integer quantidadeSolicitada = entrada.getValue();

            double estoqueDisponivel = estoqueService.calcularSaldoDisponivel(
                    produtoId,
                    dto.getEstabelecimentoOrigemId()
            );

            if (quantidadeSolicitada > estoqueDisponivel) {
                String nomeProduto = produtoRepository.findById(produtoId)
                        .map(produto -> produto.getNome())
                        .orElse("Produto " + produtoId);

                throw new IllegalArgumentException(
                        "Estoque insuficiente para o ajuste de saída do produto: "
                                + nomeProduto
                                + ". Disponível: " + estoqueDisponivel
                                + ", solicitado: " + quantidadeSolicitada
                );
            }
        }
    }

    public MovimentacaoResponseDto criarMovimentacao(MovimentacaoRequestDto requestDto) {
        return criar(requestDto);
    }

    @Transactional(readOnly = true)
    public List<MovimentacaoResponseDto> buscarVendasPendentes(Integer estabelecimentoId,
                                                               java.time.LocalDate dataInicio, java.time.LocalDate dataFim) {
        return listarVendasPendentes(estabelecimentoId);
    }

    private void validarEstoqueTransferencia(MovimentacaoRequestDto dto) {

        Map<Integer, Integer> quantidadePorProduto = new HashMap<>();

        for (ItemMovimentacaoRequestDto item : dto.getItens()) {

            if (item.getProdutoId() == null) {
                throw new IllegalArgumentException(
                        "Produto é obrigatório na transferência"
                );
            }

            if (item.getQuantidade() == null ||
                    item.getQuantidade() <= 0) {

                throw new IllegalArgumentException(
                        "A quantidade deve ser maior que zero"
                );
            }

            quantidadePorProduto.put(
                    item.getProdutoId(),
                    quantidadePorProduto.getOrDefault(
                            item.getProdutoId(),
                            0
                    ) + item.getQuantidade()
            );
        }

        for (Map.Entry<Integer, Integer> entrada :
                quantidadePorProduto.entrySet()) {

            Integer produtoId = entrada.getKey();
            Integer quantidadeSolicitada = entrada.getValue();

            var produto = produtoRepository.findById(produtoId)
                    .orElseThrow(() ->
                            new EntityNotFoundException(
                                    "Produto não encontrado com id: "
                                            + produtoId
                            )
                    );

            double saldoDisponivel =
                    estoqueService.calcularSaldoDisponivel(
                            produtoId,
                            dto.getEstabelecimentoOrigemId()
                    );

            if (quantidadeSolicitada > saldoDisponivel) {

                throw new IllegalArgumentException(
                        "Estoque insuficiente para o produto "
                                + produto.getNome()
                                + ". Disponível: "
                                + saldoDisponivel
                                + ", solicitado: "
                                + quantidadeSolicitada
                );
            }
        }
    }

    @Transactional(readOnly = true)
    public Page<MovimentacaoResponseDto> buscarHistorico(
            TipoMovimentacao tipo,
            Integer estabelecimentoId,
            int page,
            int size) {

        Pageable pageable = PageRequest.of(
                page,
                size,
                Sort.by(
                        Sort.Direction.DESC,
                        "dataHora"
                )
        );

        Page<Movimentacao> movimentacoes =
                movimentacaoRepository.buscarHistorico(
                        tipo,
                        estabelecimentoId,
                        pageable
                );

        return movimentacoes.map(movimentacao -> {

            MovimentacaoResponseDto dto =
                    mapper.toResponseDTO(movimentacao);

            List<ItemMovimentacao> itens =
                    itemRepository.findByMovimentacaoId(
                            movimentacao.getId()
                    );

            dto.setItens(
                    mapper.toItemResponseDTOList(itens)
            );

            return dto;
        });
    }

    private void validarEstoqueVenda(MovimentacaoRequestDto dto) {

        Map<Integer, Double> quantidadesPorProduto = new HashMap<>();

        for (ItemMovimentacaoRequestDto item : dto.getItens()) {

            Integer produtoId = item.getProdutoId();
            Integer quantidade = item.getQuantidade();

            if (quantidade == null || quantidade <= 0) {
                throw new IllegalArgumentException(
                        "A quantidade do produto deve ser maior que zero"
                );
            }

            if (quantidadesPorProduto.containsKey(produtoId)) {
                quantidadesPorProduto.put(
                        produtoId,
                        quantidadesPorProduto.get(produtoId) + quantidade
                );
            } else {
                quantidadesPorProduto.put(produtoId, Double.valueOf(quantidade));
            }
        }

        for (Map.Entry<Integer, Double> entrada : quantidadesPorProduto.entrySet()) {

            Integer produtoId = entrada.getKey();
            Double quantidadeSolicitada = entrada.getValue();

            double estoqueDisponivel = estoqueService.calcularSaldoDisponivel(
                    produtoId,
                    dto.getEstabelecimentoOrigemId()
            );

            if (estoqueDisponivel < quantidadeSolicitada) {

                String nomeProduto = produtoRepository.findById(produtoId)
                        .map(produto -> produto.getNome())
                        .orElse("Produto " + produtoId);

                throw new IllegalArgumentException(
                        "Estoque insuficiente para o produto: "
                                + nomeProduto
                                + ". Disponível: "
                                + estoqueDisponivel
                                + ", solicitado: "
                                + quantidadeSolicitada
                );
            }
        }
    }
}
