package io.github.dobrosav.bankaccountservice.service;

import org.apache.coyote.BadRequestException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import io.github.dobrosav.bankaccountservice.api.model.event.TransactionEventDTO;
import io.github.dobrosav.bankaccountservice.api.model.request.OpenAccountRequestDTO;
import io.github.dobrosav.bankaccountservice.api.model.response.AccountResponseDTO;
import io.github.dobrosav.bankaccountservice.db.entity.Account;
import io.github.dobrosav.bankaccountservice.db.repo.AccountRepo;
import io.github.dobrosav.bankaccountservice.exception.AccountNotFoundException;
import io.github.dobrosav.bankaccountservice.exception.ErrorType;
import io.github.dobrosav.bankaccountservice.exception.ServiceException;
import io.github.dobrosav.bankaccountservice.mapper.MapperDtoJpa;
import io.github.dobrosav.bankaccountservice.model.AccountStatus;
import io.github.dobrosav.bankaccountservice.model.AccountType;
import io.github.dobrosav.bankaccountservice.model.TransactionType;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

@Service
public class AccountService {

    private final AccountRepo accountRepository;
    private static final String BANK_PREFIX = "RS123-";
    private static final AtomicLong accountNumberSequence = new AtomicLong(1000000);
    private final KafkaTemplate<String, TransactionEventDTO> kafkaTemplate;
    private static final String TOPIC_NAME = "bank-transactions";

    private static final Logger logger = LoggerFactory.getLogger(AccountService.class);

    @Autowired
    public AccountService(AccountRepo accountRepository, KafkaTemplate<String, TransactionEventDTO> kafkaTemplate) {
        this.accountRepository = accountRepository;
        this.kafkaTemplate = kafkaTemplate;
    }

    private String generateAccountNumber() {
        return BANK_PREFIX + String.format("%07d", accountNumberSequence.getAndIncrement());
    }

    @Transactional
    public AccountResponseDTO openNewAccount(OpenAccountRequestDTO request) throws BadRequestException {
        logger.info("Opening new account for client with ID {} of type {}", request.getClientId(), request.getAccountType());
        if (request.getClientId() == null || request.getClientId() <= 0) {
            logger.warn("Client ID must be a positive number.");
            throw new BadRequestException("Client ID must be a positive number.");
        }

        Optional<Account> existingAccountByType = accountRepository.findByClientIdAndAccountType(request.getClientId(), request.getAccountType());
        if (existingAccountByType.isPresent()) {
            logger.warn("Client already has an account of type {}. Cannot open another one of the same type.", request.getAccountType());
            throw new BadRequestException("Client already has an account of type " + request.getAccountType() + ". Cannot open another one of the same type.");
        }

        Account account = new Account();
        account.setClientId(request.getClientId());
        account.setAccountType(request.getAccountType());
        account.setCurrency(request.getCurrency() != null ? request.getCurrency() : Account.Currency.RSD);
        account.setAccountNumber(generateAccountNumber());
        account.setOpenDate(LocalDate.now());
        account.setBalance(BigDecimal.ZERO);
        account.setStatus(AccountStatus.PENDING);

        Account savedAccount = accountRepository.save(account);
        logger.info("New account with ID {} opened for client with ID {} of type {}", savedAccount.getId(), request.getClientId(), request.getAccountType());
        return mapToAccountResponseDTO(savedAccount);
    }

    public AccountResponseDTO getAccountById(Long id) {
        logger.info("Getting account with ID {}", id);
        Account account = accountRepository.findById(id)
                .orElseThrow(() -> new AccountNotFoundException("Account with ID " + id + " not found."));

        return mapToAccountResponseDTO(account);
    }

    public AccountResponseDTO getAccountByAccountNumber(String accountNumber) {
        logger.info("Getting account with account number {}", accountNumber);
        Account account = accountRepository.findByAccountNumber(accountNumber);
        if (account == null) {
            logger.warn("Account with account number {} not found.", accountNumber);
            throw new ServiceException(ErrorType.ACCOUNT_NOT_FOUND, HttpStatus.NOT_FOUND);
        }
        logger.info("Account with account number {} found.", accountNumber);
        return mapToAccountResponseDTO(account);
    }

    public List<AccountResponseDTO> getAccountsByClientId(Long clientId) {
        List<Account> accounts = accountRepository.findByClientId(clientId);
        return accounts.stream()
                .map(this::mapToAccountResponseDTO)
                .collect(Collectors.toList());
    }

    public List<AccountResponseDTO> getAccountsByTypeAndStatus(AccountType accountType, AccountStatus status) {
        logger.info("Getting accounts of type {} and status {}", accountType, status);
        List<Account> accounts;
        if (accountType != null && status != null) {
            accounts = accountRepository.findByAccountTypeAndStatus(accountType, status);
        } else if (accountType != null) {
            accounts = accountRepository.findByAccountType(accountType);
        } else if (status != null) {
            accounts = accountRepository.findByStatus(status);
        } else {
            accounts = accountRepository.findAll();
        }
        logger.info("Found {} accounts of type {} and status {}", accounts.size(), accountType, status);
        return accounts.stream()
                .map(this::mapToAccountResponseDTO)
                .collect(Collectors.toList());
    }

    @Transactional
    public AccountResponseDTO updateAccountStatus(Long id, AccountStatus newStatus) throws BadRequestException {
        logger.info("Updating account with ID {} to status {}", id, newStatus);
        Account account = accountRepository.findById(id)
                .orElseThrow(() -> new AccountNotFoundException("Account with ID " + id + " not found."));


        if (account.getStatus() == AccountStatus.CLOSED && newStatus != AccountStatus.CLOSED) {
            logger.warn("Cannot reactivate a closed account.");
            throw new BadRequestException("Cannot reactivate a closed account.");
        }

        account.setStatus(newStatus);
        Account updatedAccount = accountRepository.save(account);
        logger.info("Account with ID {} updated to status {}", id, newStatus);
        return mapToAccountResponseDTO(updatedAccount);
    }

    @Transactional
    public AccountResponseDTO updateAccountBalance(Long id, BigDecimal amount, TransactionType type) throws BadRequestException {
        logger.info("Updating account with ID {} to balance {} with transaction type {}", id, amount, type);
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BadRequestException("Amount must be positive.");
        }

        Account account = accountRepository.findById(id)
                .orElseThrow(() -> new AccountNotFoundException("Account with ID " + id + " not found."));


        if (account.getStatus() != AccountStatus.ACTIVE) {
            logger.warn("Cannot perform transactions on an account that is not ACTIVE. Current status: {}", account.getStatus());
            throw new BadRequestException("Cannot perform transactions on an account that is not ACTIVE. Current status: " + account.getStatus());
        }

        BigDecimal currentBalance = account.getBalance();
        BigDecimal newBalance;

        if (type == TransactionType.DEPOSIT) {
            newBalance = currentBalance.add(amount);
        } else if (type == TransactionType.WITHDRAWAL) {
            if (currentBalance.compareTo(amount) < 0) {
                throw new BadRequestException("Insufficient funds. Current balance: " + currentBalance + ", requested withdrawal: " + amount);
            }
            newBalance = currentBalance.subtract(amount);
        } else {
            throw new BadRequestException("Invalid transaction type: " + type);
        }

        account.setBalance(newBalance);
        Account updatedAccount = accountRepository.save(account);
        logger.info("Account with ID {} updated to balance {} with transaction type {}", id, newBalance, type);

        TransactionEventDTO event = new TransactionEventDTO(id, amount, type);
        kafkaTemplate.send(TOPIC_NAME, String.valueOf(id), event);
        logger.info("Transaction event sent to Kafka topic {} for account with ID {}", TOPIC_NAME, id);

        return mapToAccountResponseDTO(updatedAccount);
    }

    @Transactional
    public AccountResponseDTO closeAccount(Long id) throws BadRequestException {
        logger.info("Closing account with ID {}", id);
        Account account = accountRepository.findById(id)
                .orElseThrow(() -> new AccountNotFoundException("Account with ID " + id + " not found."));


        if (account.getBalance().compareTo(BigDecimal.ZERO) != 0) {
            logger.warn("Account balance must be 0 before closing. Current balance: {}", account.getBalance());
            throw new BadRequestException("Account balance must be 0 before closing. Current balance: " + account.getBalance());
        }

        if (account.getStatus() == AccountStatus.CLOSED) {
            logger.warn("Account with ID {} is already closed.", id);
            throw new BadRequestException("Account with ID " + id + " is already closed.");
        }

        account.setStatus(AccountStatus.CLOSED);
        Account closedAccount = accountRepository.save(account);
        logger.info("Account with ID {} closed.", id);
        return mapToAccountResponseDTO(closedAccount);
    }

    @Transactional
    public AccountResponseDTO transferFunds(Long fromAccountId, Long toAccountId, BigDecimal amount) throws BadRequestException {
        logger.info("Initiating transfer of {} from account ID {} to account ID {}", amount, fromAccountId, toAccountId);

        if (fromAccountId.equals(toAccountId)) {
            throw new BadRequestException("Cannot transfer funds to the same account.");
        }

        Account fromAccount = accountRepository.findById(fromAccountId)
                .orElseThrow(() -> new AccountNotFoundException("Source account with ID " + fromAccountId + " not found."));

        Account toAccount = accountRepository.findById(toAccountId)
                .orElseThrow(() -> new AccountNotFoundException("Destination account with ID " + toAccountId + " not found."));

        if (fromAccount.getStatus() != AccountStatus.ACTIVE || toAccount.getStatus() != AccountStatus.ACTIVE) {
            throw new BadRequestException("Both source and destination accounts must be ACTIVE.");
        }

        if (fromAccount.getCurrency() != toAccount.getCurrency()) {
            throw new BadRequestException("Cross-currency transfers are not supported yet.");
        }

        if (fromAccount.getBalance().compareTo(amount) < 0) {
            throw new BadRequestException("Insufficient funds in the source account.");
        }

        fromAccount.setBalance(fromAccount.getBalance().subtract(amount));
        toAccount.setBalance(toAccount.getBalance().add(amount));

        accountRepository.save(fromAccount);
        accountRepository.save(toAccount);

        TransactionEventDTO event = new TransactionEventDTO(fromAccountId, amount, TransactionType.TRANSFER);
        kafkaTemplate.send(TOPIC_NAME, String.valueOf(fromAccountId), event);
        logger.info("Transfer successful. Event sent to Kafka topic {} for source account {}", TOPIC_NAME, fromAccountId);

        return mapToAccountResponseDTO(fromAccount);
    }


    private AccountResponseDTO mapToAccountResponseDTO(Account account) {
        return MapperDtoJpa.INSTANCE.mapToAccountResponseDTO(account);
    }
}